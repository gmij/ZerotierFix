package net.kaaass.zerotierfix.service;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * Concurrency and lifecycle regression tests for {@link TunTapAdapter}, {@link NDPTable},
 * and {@link ARPTable}, covering the Tunnel Receive Thread NDPTable.stop() NPE race.
 */
public class TunTapAdapterLifecycleTest {

    private static final long TEST_NETWORK_ID = 0x8056c2e21c000001L;
    private static final long IPV6_ETHER_TYPE = 34525L;

    /**
     * FileInputStream whose read() blocks until an initial sleep finishes, simulating a
     * slow-exiting Tunnel Receive Thread that outlives interrupt(joinTimeoutMs).
     */
    private static final class SlowClosingInputStream extends FileInputStream {
        private final CountDownLatch enteredRead = new CountDownLatch(1);
        private final CountDownLatch closeLatch = new CountDownLatch(1);
        private final long delayBeforeExitMs;
        private final boolean waitUntilClosed;

        SlowClosingInputStream(long delayBeforeExitMs, boolean waitUntilClosed) {
            super(FileDescriptor.in);
            this.delayBeforeExitMs = delayBeforeExitMs;
            this.waitUntilClosed = waitUntilClosed;
        }

        @Override
        public int read(byte[] b) throws IOException {
            enteredRead.countDown();
            if (waitUntilClosed) {
                try {
                    closeLatch.await();
                } catch (InterruptedException e) {
                    throw new IOException("Interrupted");
                }
                return -1;
            }
            try {
                Thread.sleep(delayBeforeExitMs);
            } catch (InterruptedException ignored) {
                // Simulate delayed cleanup after interrupt before exiting read().
                try {
                    Thread.sleep(delayBeforeExitMs);
                } catch (InterruptedException ignored2) {
                }
            }
            return -1;
        }

        @Override
        public void close() {
            closeLatch.countDown();
            // Do not close FileDescriptor.in during unit test.
        }
    }

    private static final class NonClosingOutputStream extends FileOutputStream {
        private final ByteArrayOutputStream sink = new ByteArrayOutputStream();

        NonClosingOutputStream() {
            super(FileDescriptor.out);
        }

        @Override
        public void write(byte[] b) {
            sink.write(b, 0, b.length);
        }

        @Override
        public void close() {
            // Do not close FileDescriptor.out during unit test.
        }
    }

    @Test
    public void overlappingTunnelReceiveThreads_doNotThrowNpeOrClobberActiveTables() throws Exception {
        AtomicReference<Throwable> uncaught = new AtomicReference<>();
        Thread.UncaughtExceptionHandler previousHandler = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> uncaught.compareAndSet(null, e));
        try {
            TunTapAdapter adapter = new TunTapAdapter(null, TEST_NETWORK_ID);
            SlowClosingInputStream firstIn = new SlowClosingInputStream(250, false);
            NonClosingOutputStream firstOut = new NonClosingOutputStream();
            adapter.setFileStreams(firstIn, firstOut);

            NDPTable firstNdp = adapter.getNdpTable();
            ARPTable firstArp = adapter.getArpTable();
            assertNotNull(firstNdp);
            assertNotNull(firstArp);
            assertTrue(firstNdp.isRunning());
            assertTrue(firstArp.isRunning());

            adapter.startThreads();
            assertTrue("First receive thread should enter read()",
                    firstIn.enteredRead.await(2, TimeUnit.SECONDS));

            // Short timeout returns while first thread is still alive in delayed cleanup.
            adapter.interrupt(20);
            assertTrue("First receive thread should still be alive after short join",
                    adapter.isRunning());

            // Start second generation while first thread is still exiting.
            SlowClosingInputStream secondIn = new SlowClosingInputStream(0, true);
            NonClosingOutputStream secondOut = new NonClosingOutputStream();
            adapter.setFileStreams(secondIn, secondOut);
            adapter.startThreads();
            assertTrue("Second receive thread should enter read()",
                    secondIn.enteredRead.await(2, TimeUnit.SECONDS));

            NDPTable secondNdp = adapter.getNdpTable();
            ARPTable secondArp = adapter.getArpTable();
            assertNotNull(secondNdp);
            assertNotNull(secondArp);
            assertNotSame("Second generation must get its own NDPTable", firstNdp, secondNdp);
            assertNotSame("Second generation must get its own ARPTable", firstArp, secondArp);
            assertTrue(secondNdp.isRunning());
            assertTrue(secondArp.isRunning());

            // Wait until first thread finishes its finally block; second tables must stay alive.
            Thread.sleep(450);
            assertFalse("First NDPTable must be stopped by first thread", firstNdp.isRunning());
            assertFalse("First ARPTable must be stopped by first thread", firstArp.isRunning());
            assertSame("Active NDPTable must not be nulled out by first thread",
                    secondNdp, adapter.getNdpTable());
            assertSame("Active ARPTable must not be nulled out by first thread",
                    secondArp, adapter.getArpTable());
            assertTrue("Second NDPTable must still be running", secondNdp.isRunning());
            assertTrue("Second ARPTable must still be running", secondArp.isRunning());

            // Now stop second generation cleanly.
            adapter.interrupt(0);
            adapter.join();

            assertFalse(secondNdp.isRunning());
            assertFalse(secondArp.isRunning());
            assertNull(adapter.getNdpTable());
            assertNull(adapter.getArpTable());
            assertNull("No uncaught exception expected, got: " + uncaught.get(), uncaught.get());
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previousHandler);
        }
    }

    @Test
    public void interruptAndJoin_beforeStartThreads_stopsIdleTablesWithoutNpe() throws Exception {
        TunTapAdapter adapter = new TunTapAdapter(null, TEST_NETWORK_ID);
        NDPTable ndp = adapter.getNdpTable();
        ARPTable arp = adapter.getArpTable();
        assertNotNull(ndp);
        assertNotNull(arp);
        assertTrue(ndp.isRunning());
        assertTrue(arp.isRunning());

        adapter.interrupt(0);
        adapter.join();

        assertFalse(ndp.isRunning());
        assertFalse(arp.isRunning());
        assertNull(adapter.getNdpTable());
        assertNull(adapter.getArpTable());
    }

    @Test
    public void ndpAndArpTableStop_areIdempotent() throws Exception {
        NDPTable ndp = new NDPTable();
        ARPTable arp = new ARPTable();

        InetAddress v6 = InetAddress.getByName("fd00::1");
        InetAddress v4 = InetAddress.getByName("10.147.20.1");
        ndp.setAddress(v6, 0x112233445566L);
        arp.setAddress(v4, 0x112233445566L);
        assertEquals(0x112233445566L, ndp.getMacForAddress(v6));
        assertEquals(0x112233445566L, arp.getMacForAddress(v4));

        ndp.stop();
        ndp.stop();
        arp.stop();
        arp.stop();

        assertFalse(ndp.isRunning());
        assertFalse(arp.isRunning());
        assertEquals(-1L, ndp.getMacForAddress(v6));
        assertEquals(-1L, arp.getMacForAddress(v4));
    }

    @Test
    public void onVirtualNetworkFrame_ipv6AfterTeardown_doesNotThrowNpe() {
        TunTapAdapter adapter = new TunTapAdapter(null, TEST_NETWORK_ID);
        adapter.setFileStreams(new SlowClosingInputStream(10, false), new NonClosingOutputStream());
        adapter.interrupt(0);

        // Minimal 40-byte IPv6 header (version=6, src=::1, dst=::2)
        byte[] ipv6Packet = new byte[40];
        ipv6Packet[0] = 0x60;
        ipv6Packet[23] = 1;
        ipv6Packet[39] = 2;

        // vpnSocket is null and ndpTable is stopped/null; must not throw.
        adapter.onVirtualNetworkFrame(TEST_NETWORK_ID, 0x112233445566L, 0x665544332211L,
                IPV6_ETHER_TYPE, 0, ipv6Packet);
    }
}
