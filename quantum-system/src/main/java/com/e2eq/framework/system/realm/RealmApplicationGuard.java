package com.e2eq.framework.system.realm;

import com.e2eq.framework.api.system.SystemDirectory;
import com.e2eq.framework.model.security.Realm;
import io.quarkus.logging.Log;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * One application per realm, checked where it is cheapest to catch: on startup this application asks the
 * directory which application its home realm ({@code quantum.realmConfig.defaultRealm}) belongs to
 * ({@code Realm.applicationRef}) and compares the answer with its own id
 * ({@code quantum.security.session.application-id}, else
 * {@code quantum.application-registration.application-id}).
 *
 * <p>A realm that names another application is a configuration mismatch: this application was pointed at a
 * database, ontology and database version that are another application's. Under
 * {@code quantum.realm.application-guard.mode=enforce} (the default) it then changes nothing there: startup
 * migrations, seeds and hooks are skipped ({@code FrameworkStartupCoordinator}) and every API request is refused with
 * {@link #MISMATCH_CODE} ({@code RealmApplicationGuardFilter}). {@code warn} only reports it; {@code off}
 * checks nothing.</p>
 *
 * <p>Only a proven mismatch refuses. A realm with no owner, a realm the directory does not know, and a
 * directory that could not be asked are reported at startup and let through: none of them says the realm is
 * someone else's. A service that names no application (Auth itself) or no home realm is not checked.</p>
 */
@ApplicationScoped
public class RealmApplicationGuard {

    /** The refusal's {@code errorCode}. */
    public static final String MISMATCH_CODE = "REALM_APPLICATION_MISMATCH";

    static final String MODE_PROPERTY = "quantum.realm.application-guard.mode";
    /** A directory that could not be asked is asked again after this long, when a request next arrives. */
    static final Duration RETRY = Duration.ofSeconds(30);

    public enum State {
        /** Nothing to compare: the guard is off, or no application id or home realm is configured. */
        NOT_CHECKED,
        /** The realm names this application. */
        OWNED,
        /** The realm is registered and names no application. */
        UNCLAIMED,
        /** The directory has no such realm. */
        UNREGISTERED,
        /** The directory could not be asked. */
        UNKNOWN,
        /** The realm names another application. */
        MISMATCH
    }

    /** What the directory said about the home realm. {@code owner} is set only for {@link State#MISMATCH}. */
    public record Verdict(State state, String realm, String application, String owner, String detail) {

        public String message() {
            return switch (state) {
                case NOT_CHECKED -> "realm ownership not checked: " + detail;
                case OWNED -> "realm " + realm + " belongs to application " + application;
                case UNCLAIMED -> "realm " + realm + " names no owning application; register it for " + application
                        + " (Realm.applicationRef) so another application cannot be pointed at it";
                case UNREGISTERED -> "realm " + realm + " is not registered in the directory, so nothing says it is "
                        + application + "'s";
                case UNKNOWN -> "could not ask the directory which application owns realm " + realm + ": " + detail;
                case MISMATCH -> "realm " + realm + " belongs to application " + owner + ", not " + application
                        + ": this application is configured with another application's realm "
                        + "(quantum.realmConfig.defaultRealm). Point it at its own realm";
            };
        }
    }

    @Inject
    Instance<SystemDirectory> directory;

    @ConfigProperty(name = MODE_PROPERTY, defaultValue = "enforce")
    String mode = "enforce";

    @ConfigProperty(name = "quantum.security.session.application-id")
    Optional<String> sessionApplicationId = Optional.empty();

    @ConfigProperty(name = "quantum.application-registration.application-id")
    Optional<String> registeredApplicationId = Optional.empty();

    @ConfigProperty(name = "quantum.realmConfig.defaultRealm")
    Optional<String> homeRealm = Optional.empty();

    /** The directory's realm catalog; unset, it is the injected directory's. A test supplies its own. */
    Function<String, Optional<Realm>> lookup;

    /** The clock, in milliseconds; a test supplies its own. */
    LongSupplier clock = System::currentTimeMillis;

    /** Where a directory that could not be asked is asked again: its own thread; a test runs it inline. */
    Executor refresher = task -> {
        Thread thread = new Thread(task, "realm-application-guard");
        thread.setDaemon(true);
        thread.start();
    };

    private volatile Verdict verdict;
    private volatile long askedAt;
    private final AtomicBoolean refreshing = new AtomicBoolean();

    void onStart(@Observes StartupEvent event) {
        Verdict v = verdict();
        switch (v.state()) {
            case OWNED -> Log.infof("RealmApplicationGuard: %s", v.message());
            case NOT_CHECKED -> Log.infof("RealmApplicationGuard: %s", v.message());
            case MISMATCH -> Log.errorf("RealmApplicationGuard: %s. %s", v.message(), enforcing()
                    ? "Every API request is refused with " + MISMATCH_CODE + " and startup migrations, seeds and hooks are skipped"
                    : MODE_PROPERTY + "=warn: requests are served anyway");
            default -> Log.warnf("RealmApplicationGuard: %s", v.message());
        }
    }

    /** True when requests and startup writes must be refused: the home realm is another application's. */
    public boolean refuses() {
        return enforcing() && verdict().state() == State.MISMATCH;
    }

    /**
     * The verdict on the home realm. Asked once, on the thread that first wants it (startup), and kept. Only a
     * directory that could not be asked is asked again, at most every {@link #RETRY} and never on the caller's
     * thread: a request filter calls this on the event loop and the directory is a blocking call. The caller gets
     * the verdict as it stands and the next caller gets the new one.
     */
    public Verdict verdict() {
        Verdict current = verdict;
        if (current == null) {
            synchronized (this) {
                if (verdict == null) {
                    verdict = ask();
                    askedAt = clock.getAsLong();
                }
                return verdict;
            }
        }
        if (current.state() == State.UNKNOWN && clock.getAsLong() - askedAt >= RETRY.toMillis()
                && refreshing.compareAndSet(false, true)) {
            try {
                refresher.execute(() -> {
                    try {
                        Verdict asked = ask();
                        verdict = asked;
                        askedAt = clock.getAsLong();
                        if (asked.state() == State.MISMATCH) {
                            Log.errorf("RealmApplicationGuard: %s", asked.message());
                        } else if (asked.state() != State.UNKNOWN) {
                            Log.infof("RealmApplicationGuard: %s", asked.message());
                        }
                    } finally {
                        refreshing.set(false);
                    }
                });
            } catch (RuntimeException e) {
                refreshing.set(false);
                Log.warnf(e, "RealmApplicationGuard: could not schedule asking the directory again");
            }
        }
        return verdict;
    }

    private Verdict ask() {
        String application = configured(sessionApplicationId).orElse(configured(registeredApplicationId).orElse(null));
        String realm = configured(homeRealm).orElse(null);
        if ("off".equals(normalizedMode())) {
            return new Verdict(State.NOT_CHECKED, realm, application, null, MODE_PROPERTY + "=off");
        }
        Function<String, Optional<Realm>> catalog = lookup;
        if (catalog == null) {
            if (directory == null || !directory.isResolvable()) {
                return new Verdict(State.NOT_CHECKED, realm, application, null, "this deployment has no directory");
            }
            catalog = directory.get()::findRealmByRefName;
        }
        return decide(application, realm, catalog);
    }

    /** The comparison alone: {@code lookup} is the directory's realm catalog. */
    static Verdict decide(String application, String realm, Function<String, Optional<Realm>> lookup) {
        if (application == null) {
            return new Verdict(State.NOT_CHECKED, realm, null, null, "this service names no application "
                    + "(quantum.security.session.application-id)");
        }
        if (realm == null) {
            return new Verdict(State.NOT_CHECKED, null, application, null, "no home realm is configured "
                    + "(quantum.realmConfig.defaultRealm)");
        }
        Optional<Realm> record;
        try {
            record = lookup.apply(realm);
        } catch (RuntimeException e) {
            return new Verdict(State.UNKNOWN, realm, application, null,
                    e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
        if (record == null || record.isEmpty()) {
            return new Verdict(State.UNREGISTERED, realm, application, null, null);
        }
        String owner = record.get().getApplicationRef() == null ? null : record.get().getApplicationRef().getEntityRefName();
        if (owner == null || owner.isBlank()) {
            return new Verdict(State.UNCLAIMED, realm, application, null, null);
        }
        return owner.trim().equalsIgnoreCase(application)
                ? new Verdict(State.OWNED, realm, application, null, null)
                : new Verdict(State.MISMATCH, realm, application, owner.trim(), null);
    }

    private boolean enforcing() {
        return "enforce".equals(normalizedMode());
    }

    /** {@code enforce}, {@code warn} or {@code off}; anything else is a deployment error, not a way to switch the guard off. */
    private String normalizedMode() {
        String m = mode == null ? "" : mode.trim().toLowerCase(Locale.ROOT);
        if (!m.equals("enforce") && !m.equals("warn") && !m.equals("off")) {
            throw new IllegalStateException(MODE_PROPERTY + " must be enforce, warn or off, not '" + mode + "'");
        }
        return m;
    }

    private static Optional<String> configured(Optional<String> value) {
        return value == null ? Optional.empty() : value.map(String::trim).filter(v -> !v.isEmpty());
    }
}
