package com.e2eq.framework.realmsetup;

import jakarta.enterprise.context.ApplicationScoped;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/** The application's own setup step in RealmSetupOnFirstRequestTest: records each realm, and can fail once. */
@ApplicationScoped
public class RecordingRealmSetupStep implements RealmSetupStep {

    final List<String> realms = new CopyOnWriteArrayList<>();
    final AtomicBoolean failNext = new AtomicBoolean();

    /** How many times the step set {@code realm} up (methods, not fields: callers hold a client proxy). */
    public long setUpCount(String realm) {
        return realms.stream().filter(realm::equals).count();
    }

    /** Makes the next run of the step fail. */
    public void failNext(boolean fail) {
        failNext.set(fail);
    }

    @Override
    public String name() {
        return "it-records";
    }

    @Override
    public void setUp(String realm) {
        if (failNext.getAndSet(false)) {
            throw new IllegalStateException("it-records store unavailable");
        }
        realms.add(realm);
    }
}
