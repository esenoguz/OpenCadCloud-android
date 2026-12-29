package com.opencadcloud.bench

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SurfaceLifetimeTest {
    @Test fun retirementWaitsForTheActiveWindowCallAndRejectsQueuedWork() {
        val lifetime = SurfaceLifetime()
        val token = lifetime.begin()
        val inside = CountDownLatch(1)
        val retiring = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val draw = pool.submit<Boolean> {
                lifetime.use(token) {
                    inside.countDown()
                    release.await(5, TimeUnit.SECONDS)
                } == true
            }
            assertTrue(inside.await(5, TimeUnit.SECONDS))
            val retired = pool.submit {
                retiring.countDown()
                lifetime.end()
            }
            assertTrue(retiring.await(5, TimeUnit.SECONDS))
            assertFalse(retired.isDone)
            release.countDown()
            assertTrue(draw.get(5, TimeUnit.SECONDS))
            retired.get(5, TimeUnit.SECONDS)
            assertNull(lifetime.use(token) { 1 })
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun obsoleteWorkCannotAccessReplacementWindow() {
        val lifetime = SurfaceLifetime()
        val old = lifetime.begin()
        assertEquals(1, lifetime.use(old) { 1 })
        lifetime.end()
        assertNull(lifetime.use(old) { error("retired") })
        val current = lifetime.begin()
        assertNull(lifetime.use(old) { error("obsolete") })
        assertEquals(2, lifetime.use(current) { 2 })
    }
}
