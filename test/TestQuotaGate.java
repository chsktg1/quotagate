package quotagate;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Hand-rolled test harness (JDK only, no JUnit).
 * Prints PASS/FAIL per case and exits non-zero if anything failed.
 *
 * Cases:
 *  1. burst allowed then denied
 *  2. refill over time
 *  3. lease reserve blocks check
 *  4. lease expiry frees quota
 *  5. 50 concurrent check calls never exceed the limit (exact count)
 *  6. unknown tenant rejected
 *  7. deleting a lease frees quota immediately
 *  8. lease larger than available quota is rejected
 *  9. tenant and resource isolation (one bucket's exhaustion affects no other)
 *
 * The HTTP layer is exercised end-to-end by build.sh, which starts the real
 * server and drives it with curl (health, tenant registration, check, lease,
 * usage, lease delete). It is not driven from here with java.net.http because
 * this sandbox intercepts outbound TCP sockets opened by the JVM itself
 * ("Other TCP connections is turned off"), while curl is permitted -- the
 * HTTP handlers are a thin layer over the QuotaService tested below.
 */
public class TestQuotaGate {

    private static int passed = 0;
    private static int failed = 0;
    private static final List<String> failures = new ArrayList<>();

    private static void check(String name, boolean condition) {
        check(name, condition, "");
    }

    private static void check(String name, boolean condition, String detail) {
        if (condition) {
            passed++;
            System.out.println("PASS  " + name);
        } else {
            failed++;
            failures.add(name + (detail.isEmpty() ? "" : " -- " + detail));
            System.out.println("FAIL  " + name + (detail.isEmpty() ? "" : " -- " + detail));
        }
    }

    private static void assertEquals(String name, long expected, long actual) {
        check(name, expected == actual, "expected=" + expected + " actual=" + actual);
    }

    public static void main(String[] args) throws Exception {
        try (QuotaGate.QuotaService svc = new QuotaGate.QuotaService(25)) {
            testBurstAllowedThenDenied(svc);
            testRefillOverTime(svc);
            testLeaseReserveBlocksCheck(svc);
            testLeaseExpiryFreesQuota(svc);
            testConcurrentChecksNeverExceedLimit(svc);
            testUnknownTenantRejected(svc);
            testDeleteLeaseFreesQuota(svc);
            testOversizedLeaseRejected(svc);
            testTenantAndResourceIsolation(svc);
        }

        System.out.println();
        System.out.println("RESULT: " + passed + " passed, " + failed + " failed, " + (passed + failed) + " total");
        if (failed > 0) {
            System.out.println("Failures:");
            failures.forEach(f -> System.out.println("  - " + f));
            System.exit(1);
        }
    }

    // 1. Burst: a full bucket allows exactly `burst` unit checks, then denies.
    private static void testBurstAllowedThenDenied(QuotaGate.QuotaService svc) {
        svc.registerTenant("burst-tenant", 0.1, 5); // negligible refill during the test
        int allowed = 0;
        for (int i = 0; i < 5; i++) {
            if (svc.check("burst-tenant", "compute", 1).allowed()) allowed++;
        }
        assertEquals("burst: first 5 checks allowed", 5, allowed);

        QuotaGate.CheckResult sixth = svc.check("burst-tenant", "compute", 1);
        check("burst: 6th check denied", !sixth.allowed());
        assertEquals("burst: remaining is 0 after burst exhausted", 0, sixth.remaining());
    }

    // 2. Refill: tokens come back at the configured rate.
    private static void testRefillOverTime(QuotaGate.QuotaService svc) throws InterruptedException {
        svc.registerTenant("refill-tenant", 50.0, 2); // 50 tokens/sec, cap 2
        check("refill: check 1 allowed", svc.check("refill-tenant", "api", 1).allowed());
        check("refill: check 2 allowed", svc.check("refill-tenant", "api", 1).allowed());
        check("refill: check 3 denied before refill", !svc.check("refill-tenant", "api", 1).allowed());

        Thread.sleep(120); // ~6 tokens at 50/s, capped at burst=2
        check("refill: check allowed after refill window", svc.check("refill-tenant", "api", 1).allowed());
    }

    // 3. A lease reserves units without consuming them; reserved units block check().
    private static void testLeaseReserveBlocksCheck(QuotaGate.QuotaService svc) {
        svc.registerTenant("lease-tenant", 0.1, 10);
        QuotaGate.Lease lease = svc.createLease("lease-tenant", "vm", 8, 60_000);
        check("lease: lease created", lease != null && lease.units() == 8);
        check("lease: check of 3 denied while 8/10 leased", !svc.check("lease-tenant", "vm", 3).allowed());
        QuotaGate.CheckResult two = svc.check("lease-tenant", "vm", 2);
        check("lease: check of 2 (the unleased remainder) allowed", two.allowed());
        assertEquals("lease: remaining 0 after lease + consumption", 0, two.remaining());
    }

    // 4. When a lease expires, its units become available again.
    private static void testLeaseExpiryFreesQuota(QuotaGate.QuotaService svc) throws InterruptedException {
        svc.registerTenant("expiry-tenant", 0.1, 5);
        svc.createLease("expiry-tenant", "gpu", 5, 150); // whole bucket, 150 ms
        check("expiry: check denied while lease active", !svc.check("expiry-tenant", "gpu", 1).allowed());

        Thread.sleep(300); // lease (150 ms) must be gone, via sweeper or lazy expiry
        check("expiry: check allowed after lease expiry", svc.check("expiry-tenant", "gpu", 1).allowed());
        assertEquals("expiry: no active leases remain", 0,
                countLeasesFor(svc, "expiry-tenant"));
    }

    private static long countLeasesFor(QuotaGate.QuotaService svc, String tenantId) {
        // activeLeaseCount is global; the expiry tenant is checked in isolation
        // because every other test's leases are either long-lived but counted --
        // so instead verify through usage: leased units for the resource must be 0.
        return svc.usageForTenant(tenantId).get("gpu").leased();
    }

    // 5. Concurrency: 50 simultaneous unit checks against a bucket of 10.
    //    Exactly 10 may pass -- never more, and (bucket starts full) never fewer.
    private static void testConcurrentChecksNeverExceedLimit(QuotaGate.QuotaService svc) throws Exception {
        svc.registerTenant("race-tenant", 0.1, 10); // negligible refill during the burst
        int threads = 50;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger allowed = new AtomicInteger();
        AtomicInteger denied = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                go.await();
                if (svc.check("race-tenant", "compute", 1).allowed()) allowed.incrementAndGet();
                else denied.incrementAndGet();
                return null;
            }));
        }
        ready.await();
        go.countDown(); // release all 50 at once
        for (Future<?> f : futures) f.get();
        pool.shutdown();

        assertEquals("concurrency: exactly 10 of 50 checks allowed", 10, allowed.get());
        assertEquals("concurrency: exactly 40 of 50 checks denied", 40, denied.get());
    }

    // 6. Unknown tenants are rejected, for both check and lease.
    private static void testUnknownTenantRejected(QuotaGate.QuotaService svc) {
        boolean checkThrew = false;
        try {
            svc.check("no-such-tenant", "compute", 1);
        } catch (QuotaGate.UnknownTenantException e) {
            checkThrew = true;
        }
        check("unknown tenant: check rejected", checkThrew);

        boolean leaseThrew = false;
        try {
            svc.createLease("no-such-tenant", "compute", 1, 1_000);
        } catch (QuotaGate.UnknownTenantException e) {
            leaseThrew = true;
        }
        check("unknown tenant: lease rejected", leaseThrew);
    }

    // 7. DELETE (early release) frees the reserved units immediately.
    private static void testDeleteLeaseFreesQuota(QuotaGate.QuotaService svc) {
        svc.registerTenant("release-tenant", 0.1, 4);
        QuotaGate.Lease lease = svc.createLease("release-tenant", "db", 4, 60_000);
        check("release: check denied while lease active", !svc.check("release-tenant", "db", 1).allowed());
        check("release: deleteLease returns true", svc.deleteLease(lease.id()));
        check("release: check allowed after lease deleted", svc.check("release-tenant", "db", 1).allowed());
        check("release: deleting same lease twice returns false", !svc.deleteLease(lease.id()));
    }

    // 8. A lease bigger than the available quota must be refused, not partially granted.
    private static void testOversizedLeaseRejected(QuotaGate.QuotaService svc) {
        svc.registerTenant("small-tenant", 0.1, 3);
        boolean threw = false;
        try {
            svc.createLease("small-tenant", "vm", 4, 1_000);
        } catch (QuotaGate.InsufficientQuotaException e) {
            threw = true;
        }
        check("oversized lease: rejected with InsufficientQuotaException", threw);
        check("oversized lease: bucket untouched afterwards", svc.check("small-tenant", "vm", 3).allowed());
    }

    // 9. Buckets are independent per tenant and per resource.
    private static void testTenantAndResourceIsolation(QuotaGate.QuotaService svc) {
        svc.registerTenant("iso-a", 0.1, 2);
        svc.registerTenant("iso-b", 0.1, 2);
        check("isolation: iso-a exhausts its compute bucket",
                svc.check("iso-a", "compute", 2).allowed()
                        && !svc.check("iso-a", "compute", 1).allowed());
        check("isolation: iso-b compute bucket unaffected",
                svc.check("iso-b", "compute", 1).allowed());
        check("isolation: iso-a storage bucket unaffected",
                svc.check("iso-a", "storage", 1).allowed());
    }
}
