package com.e2eq.framework.system.realm;

import com.e2eq.framework.model.persistent.base.EntityReference;
import com.e2eq.framework.model.security.Realm;
import com.e2eq.framework.system.realm.RealmApplicationGuard.State;
import com.e2eq.framework.system.realm.RealmApplicationGuard.Verdict;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RealmApplicationGuardTest {

    private static Realm realm(String refName, String owner) {
        Realm r = new Realm();
        r.setRefName(refName);
        if (owner != null) {
            EntityReference ref = new EntityReference();
            ref.setEntityRefName(owner);
            r.setApplicationRef(ref);
        }
        return r;
    }

    @Test
    void aRealmThatNamesThisApplicationIsOwnedWhateverTheCase() {
        Verdict v = RealmApplicationGuard.decide("doc-audit", "doc-audit-D1", n -> Optional.of(realm(n, "Doc-Audit")));
        assertEquals(State.OWNED, v.state());
        assertNull(v.owner());
    }

    @Test
    void aRealmThatNamesAnotherApplicationIsAMismatchNamingBoth() {
        Verdict v = RealmApplicationGuard.decide("doc-audit", "helixor-code-D1", n -> Optional.of(realm(n, "helixor-code")));
        assertEquals(State.MISMATCH, v.state());
        assertEquals("helixor-code", v.owner());
        assertTrue(v.message().contains("helixor-code-D1") && v.message().contains("helixor-code, not doc-audit"), v.message());
    }

    @Test
    void nothingProvenIsNotAMismatch() {
        assertEquals(State.UNCLAIMED, RealmApplicationGuard.decide("a", "r", n -> Optional.of(realm(n, null))).state());
        assertEquals(State.UNCLAIMED, RealmApplicationGuard.decide("a", "r", n -> Optional.of(realm(n, " "))).state());
        assertEquals(State.UNREGISTERED, RealmApplicationGuard.decide("a", "r", n -> Optional.empty()).state());
        Verdict unknown = RealmApplicationGuard.decide("a", "r", n -> { throw new IllegalStateException("directory down"); });
        assertEquals(State.UNKNOWN, unknown.state());
        assertTrue(unknown.message().contains("directory down"));
        assertEquals(State.NOT_CHECKED, RealmApplicationGuard.decide(null, "r", n -> Optional.empty()).state());
        assertEquals(State.NOT_CHECKED, RealmApplicationGuard.decide("a", null, n -> Optional.empty()).state());
    }

    private static RealmApplicationGuard guard(String mode, java.util.function.Function<String, Optional<Realm>> lookup) {
        RealmApplicationGuard g = new RealmApplicationGuard();
        g.mode = mode;
        g.sessionApplicationId = Optional.of("doc-audit");
        g.homeRealm = Optional.of("helixor-code-D1");
        g.lookup = lookup;
        return g;
    }

    @Test
    void onlyAnEnforcedMismatchRefuses() {
        assertTrue(guard("enforce", n -> Optional.of(realm(n, "helixor-code"))).refuses());
        assertEquals(false, guard("warn", n -> Optional.of(realm(n, "helixor-code"))).refuses());
        assertEquals(false, guard("enforce", n -> Optional.of(realm(n, "doc-audit"))).refuses());
        assertEquals(false, guard("enforce", n -> Optional.of(realm(n, null))).refuses());
        assertEquals(false, guard("enforce", n -> Optional.empty()).refuses());
    }

    @Test
    void offAsksNothingAndAnUnknownModeIsAnError() {
        AtomicInteger asked = new AtomicInteger();
        RealmApplicationGuard off = guard("off", n -> { asked.incrementAndGet(); return Optional.of(realm(n, "helixor-code")); });
        assertEquals(State.NOT_CHECKED, off.verdict().state());
        assertEquals(false, off.refuses());
        assertEquals(0, asked.get());
        assertThrows(IllegalStateException.class, () -> guard("disabled", n -> Optional.empty()).refuses());
    }

    @Test
    void theRegisteredApplicationIdIsUsedWhenTheSessionNamesNone() {
        RealmApplicationGuard g = guard("enforce", n -> Optional.of(realm(n, "helixor-code")));
        g.sessionApplicationId = Optional.of(" ");
        g.registeredApplicationId = Optional.of("helixor-code");
        assertEquals(State.OWNED, g.verdict().state());
    }

    @Test
    void theAnswerIsKeptAndOnlyAnUnaskableDirectoryIsAskedAgain() {
        AtomicInteger asked = new AtomicInteger();
        long[] now = {0};
        RealmApplicationGuard g = guard("enforce", n -> {
            if (asked.incrementAndGet() == 1) throw new IllegalStateException("directory down");
            return Optional.of(realm(n, "helixor-code"));
        });
        g.clock = () -> now[0];
        g.refresher = Runnable::run;
        assertEquals(State.UNKNOWN, g.verdict().state());
        assertEquals(false, g.refuses());
        assertEquals(1, asked.get());                       // not asked again within the retry interval
        now[0] = RealmApplicationGuard.RETRY.toMillis();
        assertTrue(g.refuses());
        now[0] = 10 * RealmApplicationGuard.RETRY.toMillis();
        assertEquals(State.MISMATCH, g.verdict().state());
        assertEquals(2, asked.get());                       // a known answer is kept
    }

    /** A request thread never waits on the directory: the retry runs elsewhere and the next caller sees its answer. */
    @Test
    void anUnaskableDirectoryIsAskedAgainOffTheCallersThread() {
        AtomicInteger asked = new AtomicInteger();
        long[] now = {0};
        java.util.List<Runnable> scheduled = new java.util.ArrayList<>();
        RealmApplicationGuard g = guard("enforce", n -> {
            if (asked.incrementAndGet() == 1) throw new IllegalStateException("directory down");
            return Optional.of(realm(n, "helixor-code"));
        });
        g.clock = () -> now[0];
        g.refresher = scheduled::add;
        assertEquals(State.UNKNOWN, g.verdict().state());   // startup: asked on the caller's thread
        now[0] = RealmApplicationGuard.RETRY.toMillis();
        assertEquals(false, g.refuses());                   // answered from what is known, nothing asked here
        assertEquals(false, g.refuses());
        assertEquals(1, asked.get());
        assertEquals(1, scheduled.size());                  // one retry in flight, not one per request
        scheduled.get(0).run();
        assertTrue(g.refuses());
        assertEquals(2, asked.get());
    }
}
