package com.e2eq.framework.service.seed;

import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.util.TypeLiteral;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.annotation.Annotation;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Realm setup ({@code quantum-realm-setup}) records a realm as set up only when its seeds were applied, so its
 * discovery is strict: a seed source that cannot be read fails it instead of being skipped, and a discovery that
 * lost a source is never cached for a later caller.
 */
class SeedDiscoveryStrictTest {

    @Test
    void aStrictDiscoveryFailsWhenASourceCannotBeRead() {
        for (boolean parallel : new boolean[]{false, true}) {
            SeedDiscoveryService discovery = discovery(parallel, new Failing(new AtomicInteger()), new Empty("ok"));
            IOException failure = assertThrows(IOException.class,
                    () -> discovery.discoverSeedPacks(SeedContext.builder("tenant-r1").build(), true));
            assertTrue(failure.getMessage().contains("tenant-r1"), failure.getMessage());
            assertEquals("source down", failure.getCause().getMessage());
        }
    }

    @Test
    void aLenientDiscoverySkipsTheSourceButNeverCachesThePartialResult() throws Exception {
        AtomicInteger reads = new AtomicInteger();
        SeedDiscoveryService discovery = discovery(false, new Failing(reads), new Empty("ok"));
        SeedContext context = SeedContext.builder("tenant-r1").build();

        assertEquals(List.of(), discovery.discoverSeedPacks(context));
        assertThrows(IOException.class, () -> discovery.discoverSeedPacks(context, true),
                "a strict caller does not read the partial result a lenient one saw");
        assertEquals(2, reads.get());
    }

    private static SeedDiscoveryService discovery(boolean parallel, SeedSource... sources) {
        SeedDiscoveryService discovery = new SeedDiscoveryService();
        discovery.seedSources = new Sources(List.of(sources));
        discovery.seedMetrics = new SeedMetrics() {
            @Override public void recordDiscovery(String realm, int packCount, long durationMs) { }
        };
        discovery.cacheTtlSeconds = 60;
        discovery.parallelDiscovery = parallel;
        return discovery;
    }

    record Empty(String getId) implements SeedSource {
        @Override public List<SeedPackDescriptor> loadSeedPacks(SeedContext context) { return List.of(); }
        @Override public java.io.InputStream openDataset(SeedPackDescriptor descriptor, String relativePath) {
            throw new UnsupportedOperationException();
        }
    }

    record Failing(AtomicInteger reads) implements SeedSource {
        @Override public String getId() { return "failing"; }
        @Override public List<SeedPackDescriptor> loadSeedPacks(SeedContext context) throws IOException {
            reads.incrementAndGet();
            throw new IOException("source down");
        }
        @Override public java.io.InputStream openDataset(SeedPackDescriptor descriptor, String relativePath) {
            throw new UnsupportedOperationException();
        }
    }

    record Sources(List<SeedSource> all) implements Instance<SeedSource> {
        @Override public Iterator<SeedSource> iterator() { return all.iterator(); }
        @Override public SeedSource get() { throw new UnsupportedOperationException(); }
        @Override public Instance<SeedSource> select(Annotation... qualifiers) { throw new UnsupportedOperationException(); }
        @Override public <U extends SeedSource> Instance<U> select(Class<U> subtype, Annotation... qualifiers) { throw new UnsupportedOperationException(); }
        @Override public <U extends SeedSource> Instance<U> select(TypeLiteral<U> subtype, Annotation... qualifiers) { throw new UnsupportedOperationException(); }
        @Override public boolean isUnsatisfied() { return all.isEmpty(); }
        @Override public boolean isAmbiguous() { return all.size() > 1; }
        @Override public void destroy(SeedSource instance) { }
        @Override public Handle<SeedSource> getHandle() { throw new UnsupportedOperationException(); }
        @Override public Iterable<? extends Handle<SeedSource>> handles() { throw new UnsupportedOperationException(); }
    }
}
