package com.e2eq.framework.security.principal;

import com.e2eq.framework.model.security.CredentialUserIdPassword;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The admission rule as a caller with preloaded realm and assignment data applies it. */
class ApplicationAdmissionRuleTest {

    @Test
    void theRealmsOwnApplicationAdmitsWithoutReadingTheCredential() {
        AtomicInteger reads = new AtomicInteger();
        assertTrue(PrincipalContextResolver.applicationAdmittedBy("bigbox", null, "bigbox", counting(reads, null)));
        assertEquals(0, reads.get());
    }

    @Test
    void theAssignmentsApplicationListAdmitsWithoutReadingTheCredential() {
        AtomicInteger reads = new AtomicInteger();
        assertTrue(PrincipalContextResolver.applicationAdmittedBy(null, List.of("other", "bigbox"), "bigbox", counting(reads, null)));
        assertTrue(PrincipalContextResolver.applicationAdmittedBy("other", List.of("*"), "bigbox", counting(reads, null)));
        assertEquals(0, reads.get());
    }

    @Test
    void theCredentialPatternAdmitsWhenNothingElseDoes() {
        AtomicInteger reads = new AtomicInteger();
        assertTrue(PrincipalContextResolver.applicationAdmittedBy("other", List.of("other"), "bigbox", counting(reads, pattern("*"))));
        assertTrue(PrincipalContextResolver.applicationAdmittedBy(null, null, "bigbox", counting(reads, pattern("big.*"))));
        assertEquals(2, reads.get());
    }

    @Test
    void nothingAdmitsWithoutAGrant() {
        assertFalse(PrincipalContextResolver.applicationAdmittedBy("other", List.of("other"), "bigbox", () -> pattern("other")));
        assertFalse(PrincipalContextResolver.applicationAdmittedBy(null, null, "bigbox", () -> null));
        assertFalse(PrincipalContextResolver.applicationAdmittedBy("bigbox", List.of("bigbox"), " ", () -> pattern("*")));
    }

    private static Supplier<CredentialUserIdPassword> counting(AtomicInteger reads, CredentialUserIdPassword credential) {
        return () -> {
            reads.incrementAndGet();
            return credential;
        };
    }

    private static CredentialUserIdPassword pattern(String applicationRegEx) {
        CredentialUserIdPassword credential = new CredentialUserIdPassword();
        credential.setApplicationRegEx(applicationRegEx);
        return credential;
    }
}
