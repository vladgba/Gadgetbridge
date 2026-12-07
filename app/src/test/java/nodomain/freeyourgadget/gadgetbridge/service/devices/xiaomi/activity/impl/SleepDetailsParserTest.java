/*  Copyright (C) 2026 Gadgetbridge contributors

    This file is part of Gadgetbridge.

    Gadgetbridge is free software: you can redistribute it and/or modify
    it under the terms of the GNU Affero General Public License as published
    by the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    Gadgetbridge is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU Affero General Public License for more details.

    You should have received a copy of the GNU Affero General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>. */
package nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;

import nodomain.freeyourgadget.gadgetbridge.database.DBHelper;
import nodomain.freeyourgadget.gadgetbridge.entities.GenericRespiratoryRateSample;
import nodomain.freeyourgadget.gadgetbridge.entities.GenericRespiratoryRateSampleDao;
import nodomain.freeyourgadget.gadgetbridge.entities.HeartPulseSample;
import nodomain.freeyourgadget.gadgetbridge.entities.HeartPulseSampleDao;
import nodomain.freeyourgadget.gadgetbridge.entities.XiaomiSleepStageSample;
import nodomain.freeyourgadget.gadgetbridge.entities.XiaomiSleepStageSampleDao;
import nodomain.freeyourgadget.gadgetbridge.entities.XiaomiSleepTimeSample;
import nodomain.freeyourgadget.gadgetbridge.entities.XiaomiSleepTimeSampleDao;
import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice;
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.XiaomiActivityFileId;
import nodomain.freeyourgadget.gadgetbridge.test.TestBase;

/**
 * Tests for {@link SleepDetailsParser}, covering sleep details version 6
 * (observed on Xiaomi Watch S5) and the unchanged behavior of earlier versions.
 *
 * <p>Real version 6 captures from a Watch S5 check compatibility with authentic data. Each one is an
 * exact on-device payload (CRC32 verified), published with the consent of the person who recorded it:
 * <ul>
 *   <li>{@code xiaomi-sleep-details-v6-327min.bin}: 28 stage intervals, 327 minutes, one snapshot.</li>
 *   <li>{@code xiaomi-sleep-details-v6-487min-cross-midnight.bin}: 43 stage intervals,
 *   487 minutes across midnight, including an intermediate type 17 snapshot packet.</li>
 *   <li>{@code xiaomi-sleep-details-v6-507min.bin}: 35 stage intervals, 507 minutes, intermediate
 *   snapshots and an RR packet right after a type 0x13 packet.</li>
 * </ul>
 *
 * <p>Synthetic version 6 files cover controlled scenarios and edge cases. They follow the layout
 * measured on 50 real Watch S5 files (header bitmap DF 00 10, in-bed metadata, zeroed 24-byte block,
 * heart rate series, packet framing, type 0x13 packets, leading empty type 17 packets, cumulative
 * type 17 snapshots, CRC32), but use fictitious dates (2031), constant sensor payloads and rule-based
 * hypnograms:
 * <ul>
 *   <li>{@code xiaomi-sleep-details-v6-synthetic-single-snapshot.bin}: 236 minutes, one snapshot.</li>
 *   <li>{@code xiaomi-sleep-details-v6-synthetic-cross-midnight.bin}: 397 minutes across UTC midnight,
 *   leading empty snapshot, one revised intermediate snapshot, two awake segments.</li>
 *   <li>{@code xiaomi-sleep-details-v6-synthetic-three-snapshots.bin}: 391 minutes, three cumulative
 *   snapshots with revised boundaries.</li>
 *   <li>{@code xiaomi-sleep-details-v6-synthetic-nap-summary-only.bin}: 95-minute nap with type 16
 *   summaries only and no stages.</li>
 * </ul>
 */
public class SleepDetailsParserTest extends TestBase {
    // Stage values stored in XiaomiSleepStageSample, see SleepDetailsParser.decodeStage
    private static final int STAGE_NOT_SLEEP = 0;
    private static final int STAGE_UNKNOWN = 1;
    private static final int STAGE_DEEP = 2;
    private static final int STAGE_LIGHT = 3;
    private static final int STAGE_REM = 4;
    private static final int STAGE_AWAKE = 5;

    private static final int TYPE_ACTIVITY = 0;
    private static final int SUBTYPE_SLEEP = 0x08;
    private static final int DETAIL_SUMMARY = 0x01;

    private GBDevice gbDevice;

    @Before
    @Override
    public void setUp() throws Exception {
        super.setUp();

        gbDevice = createDummyGDevice("00:11:22:33:44:55");
        DBHelper.getDevice(gbDevice, daoSession);
        DBHelper.getUser(daoSession);
    }

    @Test
    public void unknownVersionIsRejected() {
        final XiaomiActivityFileId fileId = sleepFileId(7, 1700000000);
        assertFalse(new SleepDetailsParser().parse(getContext(), gbDevice, fileId, new byte[8]));
    }

    @Test
    public void v6SyntheticParsesAllPhases() {
        final int bedTime = 1700000000;
        final int wakeupTime = bedTime + 90 * 60;

        final byte[] bytes = v6File(
                bedTime,
                wakeupTime,
                0,
                new int[][]{
                        {0, 3}, // awake
                        {1, 25}, // light
                        {2, 30}, // deep
                        {3, 20}, // rem
                        {4, 5}, // not sleep, preserved as-is (not mapped to awake)
                        {6, 7}, // unknown code -> N/A
                        {1, 0}, // zero duration must not break parsing
                }
        );

        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), bytes));

        final List<XiaomiSleepStageSample> stages = orderedStages();
        assertEquals(7, stages.size());

        final int[] expectedStages = {
                STAGE_AWAKE, STAGE_LIGHT, STAGE_DEEP, STAGE_REM, STAGE_NOT_SLEEP, STAGE_UNKNOWN, STAGE_LIGHT,
        };
        final long[] expectedDurationsMin = {3, 25, 30, 20, 5, 7, 0};
        long timestampMs = bedTime * 1000L;
        for (int i = 0; i < expectedStages.length; i++) {
            assertEquals("stage " + i, Integer.valueOf(expectedStages[i]), stages.get(i).getStage());
            assertEquals("timestamp " + i, timestampMs, stages.get(i).getTimestamp());
            timestampMs += expectedDurationsMin[i] * 60000L;
        }
        assertEquals(wakeupTime * 1000L, timestampMs);

        final XiaomiSleepTimeSample summary = singleSummary();
        assertEquals(bedTime * 1000L, summary.getTimestamp());
        assertEquals(Long.valueOf(wakeupTime * 1000L), summary.getWakeupTime());
        assertEquals(Long.valueOf(bedTime * 1000L), summary.getIntoBedTime());
        assertFalse(summary.getIsAwake());
    }

    @Test
    public void v6SyntheticAcrossMidnight() {
        // 23:50 UTC -> 00:20 UTC next day
        final int bedTime = 1725926400 - 600;
        final int wakeupTime = bedTime + 30 * 60;

        final byte[] bytes = v6File(
                bedTime,
                wakeupTime,
                1,
                new int[][]{{1, 10}, {2, 5}, {3, 15}}
        );

        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), bytes));

        final List<XiaomiSleepStageSample> stages = orderedStages();
        assertEquals(3, stages.size());
        assertEquals(bedTime * 1000L, stages.get(0).getTimestamp());
        assertEquals(1725926400L * 1000L, stages.get(1).getTimestamp()); // exactly at midnight
        assertEquals(wakeupTime * 1000L, stages.get(2).getTimestamp() + 15 * 60000L);

        final XiaomiSleepTimeSample summary = singleSummary();
        assertEquals(bedTime * 1000L, summary.getTimestamp());
        assertEquals(Long.valueOf(wakeupTime * 1000L), summary.getWakeupTime());
        assertTrue(summary.getIsAwake());
    }

    @Test
    public void v6TruncatedHeaderIsRejected() {
        final byte[] bytes = new byte[28]; // fileId + padding + 20 bytes, needs 3-byte header + 24-byte v6 block
        final ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(1700000000);
        buf.put((byte) 8);
        buf.put((byte) 6);
        buf.put((byte) 0x21);

        assertFalse(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, 1700000000), bytes));
    }

    @Test
    public void v6TruncatedExtendedHeaderIsRejected() {
        // standard v6 fields, but only 2 of the 24 extended-header bytes present
        final ByteBuffer buf = ByteBuffer.allocate(96).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(1700000000); // fileId timestamp
        buf.put((byte) 8); // timezone
        buf.put((byte) 6); // version
        buf.put((byte) 0x21); // activity / sleep / summary
        buf.put((byte) 0); // padding
        buf.put((byte) 0xdf); // 3-byte header, bit 3 (sleep quality) set
        buf.put((byte) 0x00);
        buf.put((byte) 0x10); // bit 19 (heart rate samples) set
        buf.put((byte) 1); // isAwake
        buf.putInt(1700000000); // bedTime
        buf.putInt(1700000000 + 3600); // wakeupTime
        buf.put((byte) 80); // sleep quality
        buf.put((byte) 100); // sleep efficiency
        buf.putInt(0); // sleep latency
        buf.putInt(3600); // in-bed duration
        buf.putInt(1700000000); // goBedTime (intoBedTime)
        buf.putInt(1700000000 + 3600); // leaveBedTime
        buf.putShort((short) 60); // only 2 of the 24 extended-header bytes present

        assertFalse(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, 1700000000), trim(buf)));
    }

    @Test
    public void v6TruncatedStagePacketIsRejectedWithoutThrowing() {
        final ByteBuffer buf = v6Header(1700000000, 1700000000 + 60 * 60, 0);
        buf.order(ByteOrder.LITTLE_ENDIAN);
        buf.putShort((short) 60); // unit
        buf.putShort((short) 0); // no heart-rate samples
        appendStagePacket(buf, 1700000000, new int[][]{{1, 10}, {2, 20}});

        final byte[] full = trim(buf);
        // cut the payload of the stage packet in half
        final byte[] truncated = new byte[full.length - 2];

        System.arraycopy(full, 0, truncated, 0, truncated.length);
        assertFalse(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, 1700000000), truncated));
    }

    @Test
    public void v4LegacyPathStillParsesStages() {
        final int bedTime = 1700000000;
        final int wakeupTime = bedTime + 40 * 60;

        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeFileId(out, 4, bedTime);
        out.write(0); // padding
        out.write(0x00); // header bitmask: no optional sections
        out.write(0); // isAwake
        writeIntLE(out, bedTime);
        writeIntLE(out, wakeupTime);

        final ByteBuffer packet = framedPacketBuffer();
        appendStagePacket(packet, bedTime, new int[][]{{1, 10}, {2, 20}, {3, 10}});
        final byte[] packetBytes = trim(packet);
        out.write(packetBytes, 0, packetBytes.length);
        appendCrc(out);

        final byte[] bytes = out.toByteArray();
        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(4, bedTime), bytes));

        final List<XiaomiSleepStageSample> stages = orderedStages();
        assertEquals(3, stages.size());
        assertEquals(Integer.valueOf(STAGE_LIGHT), stages.get(0).getStage());
        assertEquals(Integer.valueOf(STAGE_DEEP), stages.get(1).getStage());
        assertEquals(Integer.valueOf(STAGE_REM), stages.get(2).getStage());
        assertEquals(bedTime * 1000L, stages.get(0).getTimestamp());
        assertEquals(wakeupTime * 1000L, stages.get(2).getTimestamp() + 10 * 60000L);

        final XiaomiSleepTimeSample summary = singleSummary();
        assertEquals(bedTime * 1000L, summary.getTimestamp());
        assertEquals(Long.valueOf(wakeupTime * 1000L), summary.getWakeupTime());
    }

    @Test
    public void v6RealSession1() throws IOException {
        final byte[] bytes = readResource("xiaomi-sleep-details-v6-327min.bin");

        final int bedTime = 1788661320; // 2026-09-06 04:22:00 CEST
        final int wakeupTime = 1788680940; // 2026-09-06 09:49:00 CEST

        // bedTime2 in capture is 1788660960 (04:16:00, 6 minutes before bedTime)
        assertRealSession(bytes, bedTime, wakeupTime, 1788660960, 28,
                215, 71, 41, 0, 24452, 203);
    }

    @Test
    public void v6RealSession2AcrossMidnight() throws IOException {
        final byte[] bytes = readResource("xiaomi-sleep-details-v6-487min-cross-midnight.bin");

        final int bedTime = 1788730680; // 2026-09-06 23:38:00 CEST
        final int wakeupTime = 1788759900; // 2026-09-07 07:45:00 CEST

        // The file carries an intermediate type 17 snapshot plus the final packet;
        // only the 43 final intervals may be stored.
        // bedTime2 in capture is 1788730140 (23:29:00, 9 minutes before bedTime)
        assertRealSession(bytes, bedTime, wakeupTime, 1788730140, 43,
                262, 119, 90, 16, 35270, 230);
    }

    @Test
    public void v6RealSessionNov16ConsolidatedSnapshots() throws IOException {
        final byte[] bytes = readResource("xiaomi-sleep-details-v6-507min.bin");

        final int bedTime = 1794779640; // 2026-11-15 22:54:00 CET
        final int wakeupTime = 1794810060; // 2026-11-16 07:21:00 CET

        // The file carries intermediate type 17 snapshots (25 and 31 words) before the final 35-word
        // snapshot: the final snapshot must supersede earlier checkpoints rather than accumulate.
        // Its last RR packet follows a type 0x13 packet: 829 of the 38262 pulses come from it, and
        // were lost when 0x13 was read with one data byte.
        // bedTime2 in capture is 1794779400 (22:50:00, 4 minutes before bedTime)
        assertRealSession(bytes, bedTime, wakeupTime, 1794779400, 35,
                376, 85, 40, 6, 38262, 200);
    }

    /**
     * Imports a real capture, checks the stored stages against its type 16 summary and the expected
     * row counts, then imports it again and checks that every persisted row is unchanged.
     */
    private void assertRealSession(final byte[] bytes, final int bedTime, final int wakeupTime, final int goBedTime,
                                   final int stageCount, final long light, final long deep, final long rem,
                                   final long awake, final long heartPulses, final long respiratoryRates) {
        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), bytes));

        final List<XiaomiSleepStageSample> stages = orderedStages();
        assertEquals(stageCount, stages.size());
        assertEquals(bedTime * 1000L, stages.get(0).getTimestamp());

        final Map<Integer, Long> minutes = minutesByStage(stages, wakeupTime * 1000L);
        assertEquals(light, (long) minutes.getOrDefault(STAGE_LIGHT, 0L));
        assertEquals(deep, (long) minutes.getOrDefault(STAGE_DEEP, 0L));
        assertEquals(rem, (long) minutes.getOrDefault(STAGE_REM, 0L));
        assertEquals(awake, (long) minutes.getOrDefault(STAGE_AWAKE, 0L));
        assertEquals((wakeupTime - bedTime) / 60L, minutes.values().stream().mapToLong(Long::longValue).sum());

        // The type 16 summary of the device agrees with the stored stages
        final XiaomiSleepTimeSample summary = singleSummary();
        assertEquals(bedTime * 1000L, summary.getTimestamp());
        assertEquals(Long.valueOf(wakeupTime * 1000L), summary.getWakeupTime());
        assertEquals(Long.valueOf(goBedTime * 1000L), summary.getIntoBedTime());
        assertTrue(summary.getIsAwake()); // isAwake byte is 1 in the capture
        assertEquals(Integer.valueOf((int) (light + deep + rem)), summary.getTotalDuration());
        assertEquals(Integer.valueOf((int) light), summary.getLightSleepDuration());
        assertEquals(Integer.valueOf((int) deep), summary.getDeepSleepDuration());
        assertEquals(Integer.valueOf((int) rem), summary.getRemSleepDuration());
        assertEquals(Integer.valueOf((int) awake), summary.getAwakeDuration());

        assertEquals(heartPulses, daoSession.getHeartPulseSampleDao().count());
        assertEquals(respiratoryRates, daoSession.getGenericRespiratoryRateSampleDao().count());

        // Reprocessing the same file must be strictly idempotent, row by row
        final String state = persistedState();
        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), bytes));
        assertEquals(state, persistedState());
    }

    @Test
    public void v6SyntheticCaptureSingleSnapshot() throws IOException {
        final byte[] bytes = readResource("xiaomi-sleep-details-v6-synthetic-single-snapshot.bin");

        final int bedTime = 1930365000;
        final int wakeupTime = 1930379160; // 236 minutes later

        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), bytes));

        final List<XiaomiSleepStageSample> stages = orderedStages();
        assertEquals(13, stages.size());

        final Map<Integer, Long> minutes = minutesByStage(stages, wakeupTime * 1000L);
        assertEquals(116L, (long) minutes.getOrDefault(STAGE_LIGHT, 0L));
        assertEquals(72L, (long) minutes.getOrDefault(STAGE_DEEP, 0L));
        assertEquals(48L, (long) minutes.getOrDefault(STAGE_REM, 0L));
        assertEquals(0L, (long) minutes.getOrDefault(STAGE_AWAKE, 0L));
        assertEquals(236L, minutes.values().stream().mapToLong(Long::longValue).sum());

        assertEquals(bedTime * 1000L, stages.get(0).getTimestamp());

        final XiaomiSleepTimeSample summary = singleSummary();
        assertEquals(bedTime * 1000L, summary.getTimestamp());
        assertEquals(Long.valueOf(wakeupTime * 1000L), summary.getWakeupTime());
        assertEquals(Long.valueOf((bedTime - 420) * 1000L), summary.getIntoBedTime()); // goBedTime, 7 minutes earlier
        assertEquals(Integer.valueOf(236), summary.getTotalDuration());
        assertTrue(summary.getIsAwake());
    }

    @Test
    public void v6SyntheticCaptureCrossMidnight() throws IOException {
        final byte[] bytes = readResource("xiaomi-sleep-details-v6-synthetic-cross-midnight.bin");

        final int bedTime = 1930429800; // 22:30 UTC
        final int wakeupTime = 1930453620; // 05:07 UTC next day

        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), bytes));

        // Leading empty type 17 packet (timestamp long before bedtime), a revised intermediate snapshot
        // (13 intervals) and the final one (23 intervals): only the final intervals are stored
        final List<XiaomiSleepStageSample> stages = orderedStages();
        assertEquals(23, stages.size());

        final Map<Integer, Long> minutes = minutesByStage(stages, wakeupTime * 1000L);
        assertEquals(185L, (long) minutes.getOrDefault(STAGE_LIGHT, 0L));
        assertEquals(90L, (long) minutes.getOrDefault(STAGE_DEEP, 0L));
        assertEquals(110L, (long) minutes.getOrDefault(STAGE_REM, 0L));
        assertEquals(12L, (long) minutes.getOrDefault(STAGE_AWAKE, 0L));
        assertEquals(397L, minutes.values().stream().mapToLong(Long::longValue).sum());

        assertEquals(bedTime * 1000L, stages.get(0).getTimestamp());

        final XiaomiSleepTimeSample summary = singleSummary();
        assertEquals(bedTime * 1000L, summary.getTimestamp());
        assertEquals(Long.valueOf(wakeupTime * 1000L), summary.getWakeupTime());
        assertEquals(Long.valueOf((bedTime - 540) * 1000L), summary.getIntoBedTime());
        assertEquals(Integer.valueOf(385), summary.getTotalDuration());
        assertEquals(Integer.valueOf(12), summary.getAwakeDuration());
        assertTrue(summary.getIsAwake());

        // The RR packet right after the type 0x13 packet must be parsed too:
        // 43 RR packets, each giving one resync pulse plus one pulse per interval
        assertEquals(5143, daoSession.getHeartPulseSampleDao().count());
    }

    @Test
    public void v6SyntheticCaptureThreeSnapshotsIsConsolidatedAndIdempotent() throws IOException {
        final byte[] bytes = readResource("xiaomi-sleep-details-v6-synthetic-three-snapshots.bin");

        final int bedTime = 1930955400;
        final int wakeupTime = 1930978860; // 391 minutes later

        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), bytes));

        // Cumulative snapshots of 13, 18 and 22 intervals with revised boundaries:
        // the final snapshot must supersede the earlier ones rather than accumulate
        final List<XiaomiSleepStageSample> stages = orderedStages();
        assertEquals(22, stages.size());

        final Map<Integer, Long> minutes = minutesByStage(stages, wakeupTime * 1000L);
        assertEquals(185L, (long) minutes.getOrDefault(STAGE_LIGHT, 0L));
        assertEquals(90L, (long) minutes.getOrDefault(STAGE_DEEP, 0L));
        assertEquals(110L, (long) minutes.getOrDefault(STAGE_REM, 0L));
        assertEquals(6L, (long) minutes.getOrDefault(STAGE_AWAKE, 0L));
        assertEquals(391L, minutes.values().stream().mapToLong(Long::longValue).sum());

        final XiaomiSleepTimeSample summary = singleSummary();
        assertEquals(bedTime * 1000L, summary.getTimestamp());
        assertEquals(Long.valueOf(wakeupTime * 1000L), summary.getWakeupTime());
        assertEquals(Long.valueOf((bedTime - 240) * 1000L), summary.getIntoBedTime());
        assertEquals(Integer.valueOf(385), summary.getTotalDuration());
        assertTrue(summary.getIsAwake());

        // Reprocessing the same file must be strictly idempotent
        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), bytes));
        assertStagesEqual(stages, orderedStages());
        assertSummaryEqual(summary, singleSummary());
    }

    @Test
    public void v6SyntheticCaptureNapWithoutStagesPersistsSummary() throws IOException {
        final byte[] bytes = readResource("xiaomi-sleep-details-v6-synthetic-nap-summary-only.bin");

        final int bedTime = 1931010000;
        final int wakeupTime = 1931015700; // 95 minutes later

        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), bytes));

        // Only empty type 17 packets: no stage may be invented
        assertEquals(0, orderedStages().size());

        // The last type 16 summary (sleep duration only) must be stored for the session
        final XiaomiSleepTimeSample summary = singleSummary();
        assertEquals(bedTime * 1000L, summary.getTimestamp());
        assertEquals(Long.valueOf(wakeupTime * 1000L), summary.getWakeupTime());
        assertEquals(Long.valueOf((bedTime - 60) * 1000L), summary.getIntoBedTime());
        assertEquals(Integer.valueOf(95), summary.getTotalDuration());
        assertEquals(Integer.valueOf(0), summary.getDeepSleepDuration());
        assertTrue(summary.getIsAwake());

        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), bytes));
        assertEquals(0, orderedStages().size());
        assertSummaryEqual(summary, singleSummary());
    }

    @Test
    public void v6IntermediateSnapshotBoundaryRevision() {
        final int bedTime = 1700000000;
        final int wakeupTime = bedTime + 120 * 60;

        // Packet 1: 30m light + 31m REM + 1m light (62m)
        // Packet 2: 30m light + 32m REM (revised from 31m+1m) + 58m deep (120m)
        final ByteBuffer buf = v6Header(bedTime, wakeupTime, 1);
        buf.order(ByteOrder.LITTLE_ENDIAN);
        buf.putShort((short) 60); // unit
        buf.putShort((short) 0);  // count

        appendStagePacket(buf, bedTime, new int[][]{{1, 30}, {3, 31}, {1, 1}});
        appendStagePacket(buf, bedTime, new int[][]{{1, 30}, {3, 32}, {2, 58}});

        final byte[] bytes = withCrc(trim(buf));

        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), bytes));

        final List<XiaomiSleepStageSample> stages = orderedStages();
        // The revised boundary in packet 2 must supersede packet 1 without leaving a phantom light sample
        assertEquals(3, stages.size());

        final Map<Integer, Long> minutes = minutesByStage(stages, wakeupTime * 1000L);
        assertEquals(30L, (long) minutes.getOrDefault(STAGE_LIGHT, 0L));
        assertEquals(32L, (long) minutes.getOrDefault(STAGE_REM, 0L));
        assertEquals(58L, (long) minutes.getOrDefault(STAGE_DEEP, 0L));
        assertEquals(120L, minutes.values().stream().mapToLong(Long::longValue).sum());
    }

    @Test
    public void v6SnapshotWithFewerSegmentsButLongerDuration() {
        final int bedTime = 1700000000;
        final int wakeupTime = bedTime + 180 * 60;

        // Packet 1: 4 segments, 120 minutes total (30m light, 30m deep, 30m light, 30m REM)
        // Packet 2: 3 segments, 180 minutes total (60m light [merged], 60m deep, 60m REM)
        // Packet 2 has fewer segments (3 < 4) but longer duration (180m > 120m).
        // It must supersede Packet 1.
        final ByteBuffer buf = v6Header(bedTime, wakeupTime, 1);
        buf.order(ByteOrder.LITTLE_ENDIAN);
        buf.putShort((short) 60); // unit
        buf.putShort((short) 0);  // count

        appendStagePacket(buf, bedTime, new int[][]{{1, 30}, {2, 30}, {1, 30}, {3, 30}});
        appendStagePacket(buf, bedTime, new int[][]{{1, 60}, {2, 60}, {3, 60}});

        final byte[] bytes = withCrc(trim(buf));

        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), bytes));

        final List<XiaomiSleepStageSample> stages = orderedStages();
        assertEquals(3, stages.size());

        final Map<Integer, Long> minutes = minutesByStage(stages, wakeupTime * 1000L);
        assertEquals(60L, (long) minutes.getOrDefault(STAGE_LIGHT, 0L));
        assertEquals(60L, (long) minutes.getOrDefault(STAGE_DEEP, 0L));
        assertEquals(60L, (long) minutes.getOrDefault(STAGE_REM, 0L));
        assertEquals(180L, minutes.values().stream().mapToLong(Long::longValue).sum());
    }

    @Test
    public void v6AtomicRollbackOnPersistenceFailure() {
        final int bedTime = 1700000000;
        final int wakeupTime = bedTime + 60 * 60;

        // Initial parse of a 60m session (2 segments)
        final byte[] initialBytes = v6File(
                bedTime,
                wakeupTime,
                0,
                new int[][]{{1, 30}, {2, 30}}
        );
        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), initialBytes));
        assertEquals(2, orderedStages().size());
        final XiaomiSleepTimeSample initialSummary = singleSummary();
        assertEquals(Long.valueOf(wakeupTime * 1000L), initialSummary.getWakeupTime());
        assertFalse(initialSummary.getIsAwake());

        // Prepare an updated session file (3 segments, 90m)
        final byte[] updatedBytes = v6File(
                bedTime,
                bedTime + 90 * 60,
                1,
                new int[][]{{1, 30}, {2, 30}, {3, 30}}
        );

        // Install a SQLite trigger that forces INSERT on XIAOMI_SLEEP_STAGE_SAMPLE to fail
        daoSession.getDatabase().execSQL("CREATE TRIGGER test_fail_stage_insert BEFORE INSERT ON XIAOMI_SLEEP_STAGE_SAMPLE BEGIN SELECT RAISE(ABORT, 'forced test failure'); END;");
        try {
            assertFalse(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), updatedBytes));
        } finally {
            daoSession.getDatabase().execSQL("DROP TRIGGER IF EXISTS test_fail_stage_insert;");
        }

        // The transaction must have rolled back: both stages and summary must be fully preserved
        final List<XiaomiSleepStageSample> stagesAfterRollback = orderedStages();
        assertEquals("Original samples must be preserved after rollback", 2, stagesAfterRollback.size());
        assertEquals(bedTime * 1000L, stagesAfterRollback.get(0).getTimestamp());
        assertEquals(Integer.valueOf(STAGE_LIGHT), stagesAfterRollback.get(0).getStage());
        assertEquals(Integer.valueOf(STAGE_DEEP), stagesAfterRollback.get(1).getStage());

        final XiaomiSleepTimeSample summaryAfterRollback = singleSummary();
        assertEquals("Summary wakeup time must be rolled back to initial value", Long.valueOf(wakeupTime * 1000L), summaryAfterRollback.getWakeupTime());
        assertFalse("Summary isAwake must be rolled back to initial value", summaryAfterRollback.getIsAwake());
    }

    @Test
    public void v6SessionBoundaryRevisionAndDisjointSessions() {
        // Device A: Initial Night session (bedTime = 1700000000, preliminary wakeup = +120m, 3 segments)
        final int bedTimeA = 1700000000;
        final int prelimWakeupA = bedTimeA + 120 * 60;
        final byte[] fileA1 = v6File(
                bedTimeA,
                prelimWakeupA,
                0,
                new int[][]{{1, 40}, {2, 40}, {3, 40}}
        );
        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTimeA), fileA1));

        // Device A: Afternoon Nap (bedTime = 1700050000, 40m, 1 segment)
        final int napBedTimeA = 1700050000;
        final int napWakeupA = napBedTimeA + 40 * 60;
        final byte[] napFileA = v6File(
                napBedTimeA,
                napWakeupA,
                1,
                new int[][]{{1, 40}}
        );
        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, napBedTimeA), napFileA));

        // Device B: Separate device with overlapping session (bedTime = 1700000000, 60m)
        final GBDevice gbDeviceB = createDummyGDevice("AA:BB:CC:DD:EE:FF");
        DBHelper.getDevice(gbDeviceB, daoSession);
        final byte[] fileB = v6File(
                bedTimeA,
                bedTimeA + 60 * 60,
                0,
                new int[][]{{2, 60}}
        );
        assertTrue(new SleepDetailsParser().parse(getContext(), gbDeviceB, sleepFileId(6, bedTimeA), fileB));

        // Verify initial counts
        final long deviceAId = DBHelper.findDevice(gbDevice, daoSession).getId();
        final long deviceBId = DBHelper.findDevice(gbDeviceB, daoSession).getId();

        assertEquals(4, daoSession.getXiaomiSleepStageSampleDao().queryBuilder()
                .where(XiaomiSleepStageSampleDao.Properties.DeviceId.eq(deviceAId)).count());
        assertEquals(1, daoSession.getXiaomiSleepStageSampleDao().queryBuilder()
                .where(XiaomiSleepStageSampleDao.Properties.DeviceId.eq(deviceBId)).count());

        assertEquals(2, daoSession.getXiaomiSleepTimeSampleDao().queryBuilder()
                .where(XiaomiSleepTimeSampleDao.Properties.DeviceId.eq(deviceAId)).count());
        assertEquals(1, daoSession.getXiaomiSleepTimeSampleDao().queryBuilder()
                .where(XiaomiSleepTimeSampleDao.Properties.DeviceId.eq(deviceBId)).count());

        // Now, update Device A Night session: wakeup revised backwards to +80m (2 segments of 40m)
        // The old tail sample at +80m must be purged, while Nap and Device B remain intact.
        final int revisedWakeupA = bedTimeA + 80 * 60;
        final byte[] fileA2 = v6File(
                bedTimeA,
                revisedWakeupA,
                1,
                new int[][]{{1, 40}, {2, 40}}
        );
        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTimeA), fileA2));

        // Verify Device A Night session now has exactly 2 segments
        final List<XiaomiSleepStageSample> nightStagesA = daoSession.getXiaomiSleepStageSampleDao().queryBuilder()
                .where(
                        XiaomiSleepStageSampleDao.Properties.DeviceId.eq(deviceAId),
                        XiaomiSleepStageSampleDao.Properties.Timestamp.ge(bedTimeA * 1000L),
                        XiaomiSleepStageSampleDao.Properties.Timestamp.lt(prelimWakeupA * 1000L)
                )
                .orderAsc(XiaomiSleepStageSampleDao.Properties.Timestamp)
                .list();
        assertEquals(2, nightStagesA.size());
        assertEquals(Integer.valueOf(STAGE_LIGHT), nightStagesA.get(0).getStage());
        assertEquals(Integer.valueOf(STAGE_DEEP), nightStagesA.get(1).getStage());

        // Verify Device A Night summary is updated to revised wakeup and isAwake=true
        final XiaomiSleepTimeSample nightSummaryA = daoSession.getXiaomiSleepTimeSampleDao().queryBuilder()
                .where(
                        XiaomiSleepTimeSampleDao.Properties.DeviceId.eq(deviceAId),
                        XiaomiSleepTimeSampleDao.Properties.Timestamp.eq(bedTimeA * 1000L)
                )
                .unique();
        assertNotNull(nightSummaryA);
        assertEquals(Long.valueOf(revisedWakeupA * 1000L), nightSummaryA.getWakeupTime());
        assertTrue(nightSummaryA.getIsAwake());

        // Verify Device A Nap is completely untouched (1 segment + summary)
        final List<XiaomiSleepStageSample> napStagesA = daoSession.getXiaomiSleepStageSampleDao().queryBuilder()
                .where(
                        XiaomiSleepStageSampleDao.Properties.DeviceId.eq(deviceAId),
                        XiaomiSleepStageSampleDao.Properties.Timestamp.ge(napBedTimeA * 1000L)
                )
                .list();
        assertEquals(1, napStagesA.size());
        assertEquals(Integer.valueOf(STAGE_LIGHT), napStagesA.get(0).getStage());

        final XiaomiSleepTimeSample napSummaryA = daoSession.getXiaomiSleepTimeSampleDao().queryBuilder()
                .where(
                        XiaomiSleepTimeSampleDao.Properties.DeviceId.eq(deviceAId),
                        XiaomiSleepTimeSampleDao.Properties.Timestamp.eq(napBedTimeA * 1000L)
                )
                .unique();
        assertNotNull(napSummaryA);
        assertEquals(Long.valueOf(napWakeupA * 1000L), napSummaryA.getWakeupTime());

        // Verify Device B is completely untouched (1 segment + summary)
        final List<XiaomiSleepStageSample> stagesB = daoSession.getXiaomiSleepStageSampleDao().queryBuilder()
                .where(XiaomiSleepStageSampleDao.Properties.DeviceId.eq(deviceBId))
                .list();
        assertEquals(1, stagesB.size());
        assertEquals(Integer.valueOf(STAGE_DEEP), stagesB.get(0).getStage());

        final XiaomiSleepTimeSample summaryB = daoSession.getXiaomiSleepTimeSampleDao().queryBuilder()
                .where(XiaomiSleepTimeSampleDao.Properties.DeviceId.eq(deviceBId))
                .unique();
        assertNotNull(summaryB);
        assertEquals(Long.valueOf((bedTimeA + 60 * 60) * 1000L), summaryB.getWakeupTime());
    }

    @Test
    public void v6OlderIntermediateFileDoesNotOverwriteFinalSession() {
        final int bedTime = 1700000000;
        final int intermediateWakeup = bedTime + 400 * 60;
        final int finalWakeup = bedTime + 480 * 60;

        // Step 1: Import final file (5 segments matching 480 min, isAwake = 1)
        final byte[] finalBytes = v6File(
                bedTime,
                finalWakeup,
                1,
                new int[][]{{1, 100}, {2, 100}, {1, 100}, {3, 100}, {1, 80}}
        );
        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), finalBytes));
        final List<XiaomiSleepStageSample> stagesBefore = orderedStages();
        assertEquals(5, stagesBefore.size());
        final XiaomiSleepTimeSample summaryBefore = singleSummary();
        assertEquals(Long.valueOf(finalWakeup * 1000L), summaryBefore.getWakeupTime());
        assertTrue(summaryBefore.getIsAwake());

        // Step 2: Later import of older intermediate file (4 segments matching 400 min, isAwake = 0)
        final byte[] intermediateBytes = v6File(
                bedTime,
                intermediateWakeup,
                0,
                new int[][]{{1, 100}, {2, 100}, {1, 100}, {3, 100}}
        );
        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), intermediateBytes));

        // Expectation: Both summary and all (timestamp, stage) pairs remain unchanged from final session!
        final XiaomiSleepTimeSample summaryAfter = singleSummary();
        assertEquals(Long.valueOf(finalWakeup * 1000L), summaryAfter.getWakeupTime());
        assertTrue(summaryAfter.getIsAwake());

        final List<XiaomiSleepStageSample> stagesAfter = orderedStages();
        assertEquals(stagesBefore.size(), stagesAfter.size());
        for (int i = 0; i < stagesBefore.size(); i++) {
            assertEquals("Timestamp mismatch at index " + i, stagesBefore.get(i).getTimestamp(), stagesAfter.get(i).getTimestamp());
            assertEquals("Stage mismatch at index " + i, stagesBefore.get(i).getStage(), stagesAfter.get(i).getStage());
        }
    }

    @Test
    public void v6FinalizedSessionEarlierWakeupCorrectionAndCheckpointRejection() {
        final int bedTime = 1700000000; // 22:00
        final int initialFinalWakeup = bedTime + 120 * 60; // 00:00 (120 min)
        final int checkpointWakeup1 = bedTime + 60 * 60; // 23:00 (60 min)
        final int revisedFinalWakeup = bedTime + 80 * 60; // 23:20 (80 min)
        final int checkpointWakeup2 = bedTime + 50 * 60; // 22:50 (50 min)

        // Step 1: Initial finalized session (120 min, 3 segments, isAwake = 1)
        final byte[] initialFinalBytes = v6File(
                bedTime,
                initialFinalWakeup,
                1,
                new int[][]{{1, 40}, {2, 40}, {1, 40}}
        );
        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), initialFinalBytes));
        assertEquals(3, orderedStages().size());
        final XiaomiSleepTimeSample summaryStep1 = singleSummary();
        assertEquals(Long.valueOf(initialFinalWakeup * 1000L), summaryStep1.getWakeupTime());
        assertTrue(summaryStep1.getIsAwake());

        // Step 2: Intermediate checkpoint (60 min, isAwake = 0) is rejected
        final byte[] checkpoint1Bytes = v6File(
                bedTime,
                checkpointWakeup1,
                0,
                new int[][]{{1, 30}, {2, 30}}
        );
        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), checkpoint1Bytes));
        assertEquals(3, orderedStages().size());
        final XiaomiSleepTimeSample summaryStep2 = singleSummary();
        assertEquals(Long.valueOf(initialFinalWakeup * 1000L), summaryStep2.getWakeupTime());
        assertTrue(summaryStep2.getIsAwake());

        // Step 3: Legitimate finalized correction with earlier wakeup (80 min, 2 segments, isAwake = 1) is accepted
        final byte[] revisedFinalBytes = v6File(
                bedTime,
                revisedFinalWakeup,
                1,
                new int[][]{{1, 40}, {2, 40}}
        );
        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), revisedFinalBytes));
        final XiaomiSleepTimeSample summaryStep3 = singleSummary();
        assertEquals(Long.valueOf(revisedFinalWakeup * 1000L), summaryStep3.getWakeupTime());
        assertTrue(summaryStep3.getIsAwake());
        // The obsolete 3rd segment beyond 23:20 is purged; exactly 2 segments remain
        final List<XiaomiSleepStageSample> stagesStep3 = orderedStages();
        assertEquals(2, stagesStep3.size());
        assertEquals(bedTime * 1000L, (long) stagesStep3.get(0).getTimestamp());
        assertEquals(Integer.valueOf(STAGE_LIGHT), stagesStep3.get(0).getStage());
        assertEquals((bedTime + 40 * 60) * 1000L, (long) stagesStep3.get(1).getTimestamp());
        assertEquals(Integer.valueOf(STAGE_DEEP), stagesStep3.get(1).getStage());

        // Step 4: Another intermediate checkpoint (50 min, isAwake = 0) is still rejected
        final byte[] checkpoint2Bytes = v6File(
                bedTime,
                checkpointWakeup2,
                0,
                new int[][]{{1, 50}}
        );
        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), checkpoint2Bytes));
        assertEquals(2, orderedStages().size());
        final XiaomiSleepTimeSample summaryStep4 = singleSummary();
        assertEquals(Long.valueOf(revisedFinalWakeup * 1000L), summaryStep4.getWakeupTime());
        assertTrue(summaryStep4.getIsAwake());
    }

    @Test
    public void v6FinalizedSessionReimportBehaviorAndOrderDependencyDocumentation() {
        final int bedTime = 1700000000; // 22:00
        final int wakeup120m = bedTime + 120 * 60; // 00:00 (+120 min)
        final int wakeup80m = bedTime + 80 * 60;   // 23:20 (+80 min)

        final byte[] final120mBytes = v6File(
                bedTime,
                wakeup120m,
                1,
                new int[][]{{1, 40}, {2, 40}, {1, 40}}
        );

        final byte[] final80mBytes = v6File(
                bedTime,
                wakeup80m,
                1,
                new int[][]{{1, 40}, {2, 40}}
        );

        // Step 1: Initial finalized session (+120 min) is imported
        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), final120mBytes));
        assertEquals(Long.valueOf(wakeup120m * 1000L), singleSummary().getWakeupTime());
        assertEquals(3, orderedStages().size());

        // Step 2: Legitimate finalized correction (+80 min) arrives:
        // Updates wakeup to +80 min, and purges the obsolete tail stage beyond +80 min
        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), final80mBytes));
        assertEquals(Long.valueOf(wakeup80m * 1000L), singleSummary().getWakeupTime());
        assertEquals(2, orderedStages().size());

        // Step 3: Reimport of the earlier finalized file (+120 min):
        // Protocol Limitation Documentation:
        // The Xiaomi activity file format lacks any file generation timestamp, revision sequence
        // number, or sync counter across distinct files. Both files carry isAwake=1 and the identical
        // fileId bedtime. Consequently, the parser cannot determine whether the +120m file is an older
        // superseded version or a subsequent extension (e.g. user fell back asleep).
        // Each incoming finalized file is therefore accepted as an authoritative state update from the watch.
        // Reimporting the +120 min file re-establishes the +120 min session.
        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), final120mBytes));
        assertEquals(Long.valueOf(wakeup120m * 1000L), singleSummary().getWakeupTime());
        assertEquals(3, orderedStages().size());
    }

    @Test
    public void v6OlderCheckpointWithDifferentBedtimeDoesNotDeleteFinalizedSession() {
        final int finalBedTime = 1700000000; // 22:00
        final int wakeupTime = finalBedTime + 120 * 60; // 00:00 (120 min)
        final int checkpointBedTime = finalBedTime + 30 * 60; // 22:30 (different bedtime)

        // Step 1: Finalized session at 22:00 (3 segments, wakeup 00:00, isAwake = 1)
        final byte[] finalBytes = v6File(
                finalBedTime,
                wakeupTime,
                1,
                new int[][]{{1, 30}, {2, 30}, {1, 60}}
        );
        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, finalBedTime), finalBytes));
        final List<XiaomiSleepStageSample> stagesBefore = orderedStages();
        assertEquals(3, stagesBefore.size());
        final XiaomiSleepTimeSample summaryBefore = singleSummary();
        assertEquals(finalBedTime * 1000L, summaryBefore.getTimestamp());
        assertEquals(Long.valueOf(wakeupTime * 1000L), summaryBefore.getWakeupTime());
        assertTrue(summaryBefore.getIsAwake());

        // Step 2: An unfinalized checkpoint arrives with different bedtime (22:30) but same wakeupTime (isAwake = 0)
        final byte[] checkpointBytes = v6File(
                checkpointBedTime,
                wakeupTime,
                0,
                new int[][]{{2, 30}, {1, 60}}
        );
        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, checkpointBedTime), checkpointBytes));

        // Expectation: The finalized session at finalBedTime (22:00) MUST NOT be deleted or modified!
        final long deviceId = DBHelper.findDevice(gbDevice, daoSession).getId();
        final XiaomiSleepTimeSample finalSummaryAfter = daoSession.getXiaomiSleepTimeSampleDao().queryBuilder()
                .where(
                        XiaomiSleepTimeSampleDao.Properties.DeviceId.eq(deviceId),
                        XiaomiSleepTimeSampleDao.Properties.Timestamp.eq(finalBedTime * 1000L)
                ).unique();
        assertNotNull(finalSummaryAfter);
        assertEquals(Long.valueOf(wakeupTime * 1000L), finalSummaryAfter.getWakeupTime());
        assertTrue(finalSummaryAfter.getIsAwake());

        // All couples (timestamp, stage) of the finalized session must be completely intact
        final List<XiaomiSleepStageSample> stagesFinal = daoSession.getXiaomiSleepStageSampleDao().queryBuilder()
                .where(
                        XiaomiSleepStageSampleDao.Properties.DeviceId.eq(deviceId),
                        XiaomiSleepStageSampleDao.Properties.Timestamp.ge(finalBedTime * 1000L),
                        XiaomiSleepStageSampleDao.Properties.Timestamp.lt(wakeupTime * 1000L)
                )
                .orderAsc(XiaomiSleepStageSampleDao.Properties.Timestamp)
                .list();
        assertEquals(stagesBefore.size(), stagesFinal.size());
        for (int i = 0; i < stagesBefore.size(); i++) {
            assertEquals("Timestamp mismatch at index " + i, stagesBefore.get(i).getTimestamp(), stagesFinal.get(i).getTimestamp());
            assertEquals("Stage mismatch at index " + i, stagesBefore.get(i).getStage(), stagesFinal.get(i).getStage());
        }
    }

    @Test
    public void v6StagesParseFailureDoesNotModifyFinalizedSummary() {
        final int bedTime = 1700000000;
        final int wakeupTime = bedTime + 60 * 60;

        // Step 1: Save valid finalized session
        final byte[] validBytes = v6File(
                bedTime,
                wakeupTime,
                1,
                new int[][]{{1, 30}, {2, 30}}
        );
        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), validBytes));
        assertEquals(2, orderedStages().size());
        assertEquals(Long.valueOf(wakeupTime * 1000L), singleSummary().getWakeupTime());

        // Step 2: Incoming truncated file for same bedTime causes BufferUnderflowException during stage parsing
        final ByteBuffer buf = v6Header(bedTime, wakeupTime + 30 * 60, 1);
        buf.order(ByteOrder.LITTLE_ENDIAN);
        buf.putShort((short) 60); // HR unit
        buf.putShort((short) 0);  // HR count = 0
        // Stage packet with claimed dataLen longer than buffer
        buf.put(new byte[]{(byte) 0xfb, (byte) 0xfa, (byte) 0xfc, (byte) 0xff}); // magic
        buf.put((byte) 17); // header length
        buf.putLong(bedTime);
        buf.put((byte) 1);
        buf.put((byte) 17); // stages
        buf.order(ByteOrder.BIG_ENDIAN);
        buf.putShort((short) 100); // dataLen = 100 bytes, but buffer only has 10 bytes
        buf.put(new byte[10]);
        final byte[] truncatedBytes = withCrc(trim(buf));

        // Expectation: parse returns false, and existing finalized summary + stages are untouched!
        assertFalse(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), truncatedBytes));
        assertEquals(Long.valueOf(wakeupTime * 1000L), singleSummary().getWakeupTime());
        assertEquals(2, orderedStages().size());
    }

    @Test
    public void v6SummaryWithoutStagesDoesNotOverwriteSessionWithStages() {
        final int bedTime = 1700000000;
        final int wakeupTime = bedTime + 60 * 60;

        // Step 1: Save valid finalized session
        final byte[] validBytes = v6File(
                bedTime,
                wakeupTime,
                1,
                new int[][]{{1, 30}, {2, 30}}
        );
        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), validBytes));
        assertEquals(2, orderedStages().size());
        assertEquals(Long.valueOf(wakeupTime * 1000L), singleSummary().getWakeupTime());

        // Step 2: Incoming file with no stage packets (empty stages list)
        final ByteBuffer buf = v6Header(bedTime, wakeupTime + 30 * 60, 1);
        buf.order(ByteOrder.LITTLE_ENDIAN);
        buf.putShort((short) 60); // HR unit
        buf.putShort((short) 0);  // HR count = 0
        final byte[] emptyStagesBytes = withCrc(trim(buf));

        // Expectation: Existing finalized summary + stages are untouched: both files claim to be final and
        // nothing tells which one is newer, so the summary backed by stages is kept. New sessions without
        // stages are covered by v6NewSessionWithoutStagesPersistsSummary, checkpoints by
        // v6MatrixCheckpointWithStagesThenFinalSummaryOnly.
        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), emptyStagesBytes));
        assertEquals(Long.valueOf(wakeupTime * 1000L), singleSummary().getWakeupTime());
        assertEquals(2, orderedStages().size());
    }

    @Test
    public void v6HeaderWithHeartRateOnly() {
        final int bedTime = 1700000000;
        final int wakeupTime = bedTime + 60 * 60;
        // headerByte2 = 0x10 -> bit 19 set (HR only)
        final ByteBuffer buf = v6Header(bedTime, wakeupTime, 1, (byte) 0x10);
        buf.order(ByteOrder.LITTLE_ENDIAN);
        buf.putShort((short) 60); // unit
        buf.putShort((short) 4);  // count = 4
        buf.putInt(bedTime);      // firstRecordTime
        // Include canary magic bytes inside sample payload to ensure parser actually consumes bytes
        // and doesn't rely on readStagePacketHeader magic scanning
        buf.put(new byte[]{(byte) 0xfb, (byte) 0xfa, (byte) 0xfc, (byte) 0xff}); // canary
        appendStagePacket(buf, bedTime, new int[][]{{1, 60}});
        final byte[] bytes = withCrc(trim(buf));

        final SleepDetailsParser parser = new SleepDetailsParser();
        assertTrue(parser.parse(getContext(), gbDevice, sleepFileId(6, bedTime), bytes));
        // Offset: 62 (v6 header) + 12 (HR: 2 unit + 2 count + 4 firstRecordTime + 4 samples) = 74
        assertEquals(74, parser.getStagePacketsOffset());
        assertEquals(1, orderedStages().size());
        assertEquals(Long.valueOf(wakeupTime * 1000L), singleSummary().getWakeupTime());
    }

    @Test
    public void v6HeaderWithoutHeartRate() {
        final int bedTime = 1700000000;
        final int wakeupTime = bedTime + 60 * 60;
        // headerByte2 = 0x00 -> bit 19, 20, 21 not set (No HR, no SpO2, no Snore)
        final ByteBuffer buf = v6Header(bedTime, wakeupTime, 1, (byte) 0x00);
        buf.order(ByteOrder.LITTLE_ENDIAN);
        // Stage packet directly follows extended header at offset 62
        appendStagePacket(buf, bedTime, new int[][]{{1, 60}});
        final byte[] bytes = withCrc(trim(buf));

        final SleepDetailsParser parser = new SleepDetailsParser();
        assertTrue(parser.parse(getContext(), gbDevice, sleepFileId(6, bedTime), bytes));
        assertEquals(62, parser.getStagePacketsOffset());
        assertEquals(1, orderedStages().size());
        assertEquals(Long.valueOf(wakeupTime * 1000L), singleSummary().getWakeupTime());
    }

    @Test
    public void v6HeaderWithSpO2() {
        final int bedTime = 1700000000;
        final int wakeupTime = bedTime + 60 * 60;
        // headerByte2 = 0x18 -> bit 19 (0x10) and bit 20 (0x08) set (HR + SpO2)
        final ByteBuffer buf = v6Header(bedTime, wakeupTime, 1, (byte) 0x18);
        buf.order(ByteOrder.LITTLE_ENDIAN);
        // HR block (12 bytes)
        buf.putShort((short) 60); // unit
        buf.putShort((short) 4);  // count
        buf.putInt(bedTime);      // firstRecordTime
        buf.put(new byte[]{70, 75, 72, 71}); // 4 HR samples
        // SpO2 block (12 bytes) with canary magic bytes in sample payload
        buf.putShort((short) 60); // unit
        buf.putShort((short) 4);  // count
        buf.putInt(bedTime);      // firstRecordTime
        buf.put(new byte[]{(byte) 0xfb, (byte) 0xfa, (byte) 0xfc, (byte) 0xff}); // canary
        appendStagePacket(buf, bedTime, new int[][]{{1, 60}});
        final byte[] bytes = withCrc(trim(buf));

        final SleepDetailsParser parser = new SleepDetailsParser();
        assertTrue(parser.parse(getContext(), gbDevice, sleepFileId(6, bedTime), bytes));
        // Offset: 62 (v6 header) + 12 (HR) + 12 (SpO2) = 86
        assertEquals(86, parser.getStagePacketsOffset());
        assertEquals(1, orderedStages().size());
        assertEquals(Long.valueOf(wakeupTime * 1000L), singleSummary().getWakeupTime());
    }

    @Test
    public void v6HeaderWithBit21SeriesConsumesU16Samples() {
        final int bedTime = 1700000000;
        final int wakeupTime = bedTime + 60 * 60;
        // headerByte2 = 0x14 -> bit 19 (0x10) and bit 21 (0x04) set. Bit 21 is reported as a u16 HRV
        // series on the Smart Band 11 and Smart Band 10 Pro; it was never seen set on the Watch S5.
        final ByteBuffer buf = v6Header(bedTime, wakeupTime, 1, (byte) 0x14);
        buf.order(ByteOrder.LITTLE_ENDIAN);
        // HR block (12 bytes)
        buf.putShort((short) 60); // unit
        buf.putShort((short) 4);  // count
        buf.putInt(bedTime);      // firstRecordTime
        buf.put(new byte[]{70, 75, 72, 71}); // 4 HR samples
        // Bit 21 block (12 bytes: 8 bytes metadata + 2 u16 samples), canary magic bytes as samples
        buf.putShort((short) 600); // unit
        buf.putShort((short) 2);   // count
        buf.putInt(bedTime);       // firstRecordTime
        buf.put(new byte[]{(byte) 0xfb, (byte) 0xfa, (byte) 0xfc, (byte) 0xff}); // canary
        appendStagePacket(buf, bedTime, new int[][]{{1, 60}});
        final byte[] bytes = withCrc(trim(buf));

        final SleepDetailsParser parser = new SleepDetailsParser();
        assertTrue(parser.parse(getContext(), gbDevice, sleepFileId(6, bedTime), bytes));
        // Offset: 62 (v6 header) + 12 (HR) + 12 (bit 21, 2 x u16) = 86
        assertEquals(86, parser.getStagePacketsOffset());
        assertEquals(1, orderedStages().size());
        assertEquals(Long.valueOf(wakeupTime * 1000L), singleSummary().getWakeupTime());
    }

    @Test
    public void v6HeaderWithHrvSummaryBitsAndAllKnownSeries() {
        final int bedTime = 1700000000;
        final int wakeupTime = bedTime + 60 * 60;
        // Bitmap DF FF FC as reported on the Smart Band 11: bits 8..18 (24-byte block), 19, 20 and 21 set
        final byte[] block = new byte[24];
        for (int i = 0; i < block.length; i++) {
            block[i] = (byte) (0x21 + i); // non-zero content must not shift the following offsets
        }
        final ByteBuffer buf = v6Header(bedTime, wakeupTime, 1, (byte) 0xff, (byte) 0xfc, block);
        buf.order(ByteOrder.LITTLE_ENDIAN);
        buf.putShort((short) 60).putShort((short) 2).putInt(bedTime).put(new byte[]{60, 61}); // HR, 10 bytes
        buf.putShort((short) 60).putShort((short) 3).putInt(bedTime).put(new byte[]{97, 96, 98}); // SpO2, 11 bytes
        buf.putShort((short) 600).putShort((short) 1).putInt(bedTime).putShort((short) 33); // bit 21, 10 bytes
        appendStagePacket(buf, bedTime, new int[][]{{1, 30}, {2, 30}});
        final byte[] bytes = withCrc(trim(buf));

        final SleepDetailsParser parser = new SleepDetailsParser();
        assertTrue(parser.parse(getContext(), gbDevice, sleepFileId(6, bedTime), bytes));
        assertEquals(62 + 10 + 11 + 10, parser.getStagePacketsOffset());
        assertEquals(2, orderedStages().size());
        assertEquals(Long.valueOf(wakeupTime * 1000L), singleSummary().getWakeupTime());
    }

    @Test
    public void v6HeaderWithUnknownBit22SeriesIsLeftToPacketScan() {
        final int bedTime = 1700000000;
        final int wakeupTime = bedTime + 60 * 60;
        // headerByte2 = 0x12 -> bit 19 and bit 22 set. Bit 22 was never seen set, its sample size is
        // unknown, so the parser must not guess it and find the stage packet by scanning instead.
        final ByteBuffer buf = v6Header(bedTime, wakeupTime, 1, (byte) 0x12);
        buf.order(ByteOrder.LITTLE_ENDIAN);
        buf.putShort((short) 60).putShort((short) 2).putInt(bedTime).put(new byte[]{60, 61}); // HR, 10 bytes
        buf.putShort((short) 60).putShort((short) 3).putInt(bedTime); // bit 22 series, 3 floats
        buf.putFloat(1.5f).putFloat(0.0f).putFloat(2.5f);
        appendStagePacket(buf, bedTime, new int[][]{{1, 30}, {3, 30}});
        final byte[] bytes = withCrc(trim(buf));

        final SleepDetailsParser parser = new SleepDetailsParser();
        assertTrue(parser.parse(getContext(), gbDevice, sleepFileId(6, bedTime), bytes));
        assertEquals(62 + 10, parser.getStagePacketsOffset());
        assertEquals(2, orderedStages().size());
        assertEquals(Long.valueOf(wakeupTime * 1000L), singleSummary().getWakeupTime());
    }

    // Unknown bit 22 / 23 data is crossed by the packet header scan, as for every version. The tests
    // below put a fake packet magic in that data and record what the scan does with it.

    @Test
    public void v6FakeFlagOnlyPacketInUnknownSeriesIsSkipped() {
        final int bedTime = 1700000000;
        final ByteBuffer buf = v6HeaderWithUnknownBit22Data(bedTime);
        appendPacket(buf, bedTime, 0x02, 1, new byte[0]); // fake flag-only packet
        buf.put((byte) 0x05);
        appendStagePacket(buf, bedTime, new int[][]{{1, 30}, {3, 30}});

        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), withCrc(trim(buf))));
        assertStageTimestamps(bedTime, 0, 30);
    }

    @Test
    public void v6FakeStagePacketInUnknownSeriesForAnotherTimestampIsNotStored() {
        final int bedTime = 1700000000;
        final ByteBuffer buf = v6HeaderWithUnknownBit22Data(bedTime);
        appendPacket(buf, bedTime - 12345, 17, 4, new byte[]{0x10, 0x05, 0x20, 0x05}); // fake type 17
        appendStagePacket(buf, bedTime, new int[][]{{1, 30}, {3, 30}});

        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), withCrc(trim(buf))));
        assertStageTimestamps(bedTime, 0, 30);
    }

    @Test
    public void v6FakePacketInUnknownSeriesHidingTheStagePacketLosesItsStages() {
        final int bedTime = 1700000000;
        final ByteBuffer buf = v6HeaderWithUnknownBit22Data(bedTime);
        appendPacket(buf, bedTime, 0x30, 20, new byte[0]); // fake packet whose data covers the real one
        appendStagePacket(buf, bedTime, new int[][]{{1, 30}, {3, 30}});

        // The stage packet is lost, the summary is kept
        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), withCrc(trim(buf))));
        assertEquals(0, orderedStages().size());
        assertEquals(bedTime * 1000L, singleSummary().getTimestamp());
    }

    @Test
    public void v6FakePacketInUnknownSeriesPastTheEndIsReportedAsFailure() {
        final int bedTime = 1700000000;
        final ByteBuffer buf = v6HeaderWithUnknownBit22Data(bedTime);
        appendPacket(buf, bedTime, 0x30, 0x7fff, new byte[0]); // fake packet longer than the file
        appendStagePacket(buf, bedTime, new int[][]{{1, 30}, {3, 30}});

        // Same handling as a truncated file: failure reported, summary of the new session kept, no stage
        assertFalse(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), withCrc(trim(buf))));
        assertEquals(0, orderedStages().size());
        assertEquals(bedTime * 1000L, singleSummary().getTimestamp());
    }

    /**
     * Version 6 header with heart rate (bit 19) and an unknown bit 22 series, followed by a few bytes of
     * that series. The caller appends the rest of the unknown data and the packets.
     */
    private static ByteBuffer v6HeaderWithUnknownBit22Data(final int bedTime) {
        final ByteBuffer buf = v6Header(bedTime, bedTime + 60 * 60, 1, (byte) 0x12);
        buf.order(ByteOrder.LITTLE_ENDIAN);
        buf.putShort((short) 60).putShort((short) 0); // heart rate, no samples
        buf.putShort((short) 60).putShort((short) 4).putInt(bedTime); // bit 22 series header
        buf.put(new byte[]{0x01, 0x02});
        return buf;
    }

    @Test
    public void v6TruncatedSampleSeriesIsRejected() {
        final int bedTime = 1700000000;
        final ByteBuffer buf = v6Header(bedTime, bedTime + 60 * 60, 1);
        buf.order(ByteOrder.LITTLE_ENDIAN);
        buf.putShort((short) 60);
        buf.putShort((short) 500); // declares 500 heart rate samples
        buf.putInt(bedTime);
        buf.put(new byte[]{60, 61, 62});
        final byte[] bytes = withCrc(trim(buf));

        assertFalse(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), bytes));
        assertEquals(0, daoSession.getXiaomiSleepTimeSampleDao().count());
    }

    @Test
    public void v6NewSessionWithoutStagesPersistsSummary() {
        final int bedTime = 1700000000;
        final int wakeupTime = bedTime + 50 * 60;
        final byte[] bytes = v6SummaryOnlyFile(bedTime, wakeupTime, 1, 48);

        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), bytes));
        assertEquals(0, orderedStages().size());
        final XiaomiSleepTimeSample summary = singleSummary();
        assertEquals(bedTime * 1000L, summary.getTimestamp());
        assertEquals(Long.valueOf(wakeupTime * 1000L), summary.getWakeupTime());
        assertEquals(Integer.valueOf(48), summary.getTotalDuration());
        assertTrue(summary.getIsAwake());

        // A repeated sync of the same file changes nothing
        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), bytes));
        assertEquals(0, orderedStages().size());
        assertSummaryEqual(summary, singleSummary());
    }

    @Test
    public void v5NewSessionWithoutStagesPersistsSummary() {
        final int bedTime = 1700000000;
        final int wakeupTime = bedTime + 40 * 60;

        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeFileId(out, 5, bedTime);
        out.write(0); // padding
        out.write(0x00); // 2-byte header bitmask: no optional sections
        out.write(0x00);
        out.write(1); // isAwake
        writeIntLE(out, bedTime);
        writeIntLE(out, wakeupTime);
        out.write(95); // sleep efficiency
        writeIntLE(out, 120); // sleep latency
        writeIntLE(out, wakeupTime - (bedTime - 120)); // in-bed duration
        writeIntLE(out, bedTime - 120); // goBedTime
        writeIntLE(out, wakeupTime); // leaveBedTime
        final ByteBuffer packet = framedPacketBuffer();
        appendSummaryPacket(packet, bedTime, 38, 0, 0, 0, 0, 0x01);
        final byte[] packetBytes = trim(packet);
        out.write(packetBytes, 0, packetBytes.length);
        appendCrc(out);

        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(5, bedTime), out.toByteArray()));
        assertEquals(0, orderedStages().size());
        final XiaomiSleepTimeSample summary = singleSummary();
        assertEquals(bedTime * 1000L, summary.getTimestamp());
        assertEquals(Long.valueOf(wakeupTime * 1000L), summary.getWakeupTime());
        assertEquals(Long.valueOf((bedTime - 120) * 1000L), summary.getIntoBedTime());
        assertEquals(Integer.valueOf(38), summary.getTotalDuration());
    }

    @Test
    public void v4NewSessionWithoutStagesPersistsSummary() {
        final int bedTime = 1700000000;
        final int wakeupTime = bedTime + 40 * 60;

        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeFileId(out, 4, bedTime);
        out.write(0); // padding
        out.write(0x00); // header bitmask: no optional sections
        out.write(1); // isAwake
        writeIntLE(out, bedTime);
        writeIntLE(out, wakeupTime);
        appendCrc(out);

        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(4, bedTime), out.toByteArray()));
        assertEquals(0, orderedStages().size());
        final XiaomiSleepTimeSample summary = singleSummary();
        assertEquals(bedTime * 1000L, summary.getTimestamp());
        assertEquals(Long.valueOf(wakeupTime * 1000L), summary.getWakeupTime());
    }

    @Test
    public void v6SummaryOnlySessionIsCompletedByLaterFileWithStages() {
        final int bedTime = 1700000000;
        final int wakeupTime = bedTime + 60 * 60;

        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime),
                v6SummaryOnlyFile(bedTime, wakeupTime, 1, 60)));
        assertEquals(0, orderedStages().size());
        assertEquals(Integer.valueOf(60), singleSummary().getTotalDuration());

        // A later file for the same session now carries stages
        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime),
                v6File(bedTime, wakeupTime, 1, new int[][]{{1, 20}, {2, 25}, {3, 15}})));
        final List<XiaomiSleepStageSample> stages = orderedStages();
        assertEquals(3, stages.size());
        assertEquals(bedTime * 1000L, stages.get(0).getTimestamp());
        assertEquals(Long.valueOf(wakeupTime * 1000L), singleSummary().getWakeupTime());

        // Replaying the summary-only file afterwards must not touch the completed session
        final XiaomiSleepTimeSample completed = singleSummary();
        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime),
                v6SummaryOnlyFile(bedTime, wakeupTime, 1, 60)));
        assertStagesEqual(stages, orderedStages());
        assertSummaryEqual(completed, singleSummary());
    }

    @Test
    public void v6SummaryOnlyCheckpointIsReplacedByFinalSummaryOnly() {
        final int bedTime = 1700000000;

        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime),
                v6SummaryOnlyFile(bedTime, bedTime + 30 * 60, 0, 30)));
        assertFalse(singleSummary().getIsAwake());

        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime),
                v6SummaryOnlyFile(bedTime, bedTime + 45 * 60, 1, 45)));
        final XiaomiSleepTimeSample summary = singleSummary();
        assertTrue(summary.getIsAwake());
        assertEquals(Long.valueOf((bedTime + 45 * 60) * 1000L), summary.getWakeupTime());
        assertEquals(Integer.valueOf(45), summary.getTotalDuration());

        // An older checkpoint replayed afterwards is ignored
        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime),
                v6SummaryOnlyFile(bedTime, bedTime + 30 * 60, 0, 30)));
        assertSummaryEqual(summary, singleSummary());
    }

    @Test
    public void v6StagesParseFailureOnNewSessionStillPersistsSummary() {
        final int bedTime = 1700000000;
        final int wakeupTime = bedTime + 60 * 60;
        final ByteBuffer buf = v6Header(bedTime, wakeupTime, 1);
        buf.order(ByteOrder.LITTLE_ENDIAN);
        buf.putShort((short) 60); // HR unit
        buf.putShort((short) 0);  // HR count = 0
        appendStagePacket(buf, bedTime, new int[][]{{1, 30}, {2, 30}});
        final byte[] full = trim(buf);
        final byte[] truncated = new byte[full.length - 2]; // cut the stage packet payload
        System.arraycopy(full, 0, truncated, 0, truncated.length);

        // As before version 6 support: failure is reported, the header summary is kept, no stage is stored
        assertFalse(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), truncated));
        assertEquals(0, orderedStages().size());
        final XiaomiSleepTimeSample summary = singleSummary();
        assertEquals(bedTime * 1000L, summary.getTimestamp());
        assertEquals(Long.valueOf(wakeupTime * 1000L), summary.getWakeupTime());
    }

    // Arrival order matrix for files describing the same session (same bedTime). Each scenario is run in
    // both orders on an empty database, then every file is imported again in the same order: the
    // reimport must not change anything.

    @Test
    public void v6MatrixSummaryOnlyThenSummaryWithStages() {
        final int bedTime = 1700000000;
        final byte[] summaryOnly = v6SummaryOnlyFile(bedTime, bedTime + 60 * 60, 1, 55);
        final byte[] withStages = v6File(bedTime, bedTime + 60 * 60, 1, new int[][]{{1, 20}, {2, 25}, {3, 15}});

        final String forward = importTwice(summaryOnly, withStages);
        assertEquals(3, orderedStages().size());
        assertEquals(Long.valueOf((bedTime + 60 * 60) * 1000L), singleSummary().getWakeupTime());

        final String reverse = importTwice(withStages, summaryOnly);
        assertEquals(forward, reverse);
    }

    @Test
    public void v6MatrixCheckpointWithStagesThenFinalSummaryOnly() {
        final int bedTime = 1700000000;
        final int checkpointWakeup = bedTime + 60 * 60;
        final int finalWakeup = bedTime + 90 * 60;
        final byte[] checkpoint = v6File(bedTime, checkpointWakeup, 0, new int[][]{{1, 30}, {2, 30}});
        final byte[] finalSummaryOnly = v6SummaryOnlyFile(bedTime, finalWakeup, 1, 85);

        // The final summary replaces the checkpoint summary. The checkpoint stages are kept as they are:
        // nothing is generated for the last 30 minutes, which the stages do not cover.
        importTwice(checkpoint, finalSummaryOnly);
        final XiaomiSleepTimeSample summary = singleSummary();
        assertTrue(summary.getIsAwake());
        assertEquals(Long.valueOf(finalWakeup * 1000L), summary.getWakeupTime());
        assertEquals(Integer.valueOf(85), summary.getTotalDuration());
        final List<XiaomiSleepStageSample> stages = orderedStages();
        assertEquals(2, stages.size());
        assertEquals(bedTime * 1000L, stages.get(0).getTimestamp());
        assertEquals((bedTime + 30 * 60) * 1000L, stages.get(1).getTimestamp());

        // Reverse order: the checkpoint is older than the stored final summary and is rejected, stages
        // included, so the session keeps no stages. Stages are only stored with the summary of their file.
        importTwice(finalSummaryOnly, checkpoint);
        final XiaomiSleepTimeSample reverseSummary = singleSummary();
        assertTrue(reverseSummary.getIsAwake());
        assertEquals(Long.valueOf(finalWakeup * 1000L), reverseSummary.getWakeupTime());
        assertEquals(Integer.valueOf(85), reverseSummary.getTotalDuration());
        assertEquals(0, orderedStages().size());
    }

    @Test
    public void v6MatrixCheckpointWithStagesThenShorterFinalSummaryOnly() {
        final int bedTime = 1700000000;
        final byte[] checkpoint = v6File(bedTime, bedTime + 60 * 60, 0, new int[][]{{1, 30}, {2, 30}});
        final byte[] shorterFinalSummaryOnly = v6SummaryOnlyFile(bedTime, bedTime + 45 * 60, 1, 40);

        // A summary without stages that would end before the stored stages is not applied, in either
        // order the stages stay inside the session window
        importTwice(checkpoint, shorterFinalSummaryOnly);
        assertFalse(singleSummary().getIsAwake());
        assertEquals(Long.valueOf((bedTime + 60 * 60) * 1000L), singleSummary().getWakeupTime());
        assertEquals(2, orderedStages().size());

        importTwice(shorterFinalSummaryOnly, checkpoint);
        assertTrue(singleSummary().getIsAwake());
        assertEquals(Long.valueOf((bedTime + 45 * 60) * 1000L), singleSummary().getWakeupTime());
        assertEquals(0, orderedStages().size());
    }

    @Test
    public void v6MatrixFinalAndOlderCheckpointBothWithStages() {
        final int bedTime = 1700000000;
        final byte[] finalFile = v6File(bedTime, bedTime + 90 * 60, 1, new int[][]{{1, 30}, {2, 30}, {3, 30}});
        final byte[] checkpoint = v6File(bedTime, bedTime + 60 * 60, 0, new int[][]{{1, 40}, {2, 20}});

        final String forward = importTwice(finalFile, checkpoint);
        final List<XiaomiSleepStageSample> stages = orderedStages();
        assertEquals(3, stages.size());
        assertEquals((bedTime + 30 * 60) * 1000L, stages.get(1).getTimestamp());
        assertTrue(singleSummary().getIsAwake());

        final String reverse = importTwice(checkpoint, finalFile);
        assertEquals(forward, reverse);
    }

    @Test
    public void v6MatrixContradictoryFinalizedSummaries() {
        final int bedTime = 1700000000;

        // Finalized summary backed by stages against a finalized summary without stages: the summary
        // backed by stages is kept in both orders
        final byte[] withStages = v6File(bedTime, bedTime + 90 * 60, 1, new int[][]{{1, 30}, {2, 30}, {3, 30}});
        final byte[] summaryOnly = v6SummaryOnlyFile(bedTime, bedTime + 120 * 60, 1, 110);
        final String forward = importTwice(withStages, summaryOnly);
        assertEquals(Long.valueOf((bedTime + 90 * 60) * 1000L), singleSummary().getWakeupTime());
        assertEquals(3, orderedStages().size());
        assertEquals(forward, importTwice(summaryOnly, withStages));

        // Two finalized files with stages: nothing in the files orders them, so the last one imported
        // wins, with its own stages only (see v6FinalizedSessionReimportBehaviorAndOrderDependencyDocumentation)
        final byte[] longer = v6File(bedTime, bedTime + 90 * 60, 1, new int[][]{{1, 30}, {2, 30}, {3, 30}});
        final byte[] shorter = v6File(bedTime, bedTime + 80 * 60, 1, new int[][]{{2, 50}, {1, 30}});
        importTwice(longer, shorter);
        assertEquals(Long.valueOf((bedTime + 80 * 60) * 1000L), singleSummary().getWakeupTime());
        assertStageTimestamps(bedTime, 0, 50);
        importTwice(shorter, longer);
        assertEquals(Long.valueOf((bedTime + 90 * 60) * 1000L), singleSummary().getWakeupTime());
        assertStageTimestamps(bedTime, 0, 30, 60);

        // Two finalized files without stages: the last one imported wins as well
        final byte[] summaryOnly60 = v6SummaryOnlyFile(bedTime, bedTime + 60 * 60, 1, 55);
        final byte[] summaryOnly70 = v6SummaryOnlyFile(bedTime, bedTime + 70 * 60, 1, 66);
        importTwice(summaryOnly60, summaryOnly70);
        assertEquals(Integer.valueOf(66), singleSummary().getTotalDuration());
        importTwice(summaryOnly70, summaryOnly60);
        assertEquals(Integer.valueOf(55), singleSummary().getTotalDuration());
        assertEquals(0, orderedStages().size());
    }

    @Test
    public void v6MatrixStagesCoveringPartOfTheSummary() {
        final int bedTime = 1700000000;
        // Stages cover 60 of the 90 minutes of the summary
        final byte[] partial = v6File(bedTime, bedTime + 90 * 60, 1, new int[][]{{1, 30}, {2, 30}});

        importTwice(partial);
        assertEquals(Long.valueOf((bedTime + 90 * 60) * 1000L), singleSummary().getWakeupTime());
        // Exactly the stages of the file: no stage is added for the uncovered end of the session
        assertStageTimestamps(bedTime, 0, 30);
    }

    @Test
    public void v6SummaryOnlyFileUpdatesSessionStoredBySleepStagesParser() {
        final int bedTime = 1700000000;
        // Sleep stages files store their summary with isAwake = false, as SleepStagesParser always does
        assertTrue(new SleepStagesParser().parse(getContext(), gbDevice, sleepFileId(2, bedTime),
                sleepStagesV2File(bedTime, bedTime + 60 * 60, new int[][]{{0, 3}, {30 * 60, 2}})));
        assertFalse(singleSummary().getIsAwake());
        assertEquals(2, orderedStages().size());

        // A finalized details file without stages updates the summary, as before version 6 support,
        // and leaves the stored stages alone
        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime),
                v6SummaryOnlyFile(bedTime, bedTime + 70 * 60, 1, 65)));
        assertTrue(singleSummary().getIsAwake());
        assertEquals(Long.valueOf((bedTime + 70 * 60) * 1000L), singleSummary().getWakeupTime());
        assertStageTimestamps(bedTime, 0, 30);
    }

    @Test
    public void v6FlagOnlyPacket0x13DoesNotHideNextPacket() {
        final int bedTime = 1700000000;
        final int wakeupTime = bedTime + 60 * 60;
        final ByteBuffer buf = v6Header(bedTime, wakeupTime, 1);
        buf.order(ByteOrder.LITTLE_ENDIAN);
        buf.putShort((short) 60); // HR unit
        buf.putShort((short) 0);  // HR count = 0
        // Type 0x13 declares 1 data byte but carries none, as in the Watch S5 files
        appendPacket(buf, bedTime * 1_000_000_000L, 0x13, 1, new byte[0]);
        // RR intervals packet (timestamp in ms): 5 intervals of 1000 ms
        appendPacket(buf, bedTime * 1000L, 0x01, 5, new byte[]{100, 100, 100, 100, 100});
        appendStagePacket(buf, bedTime, new int[][]{{1, 60}});
        final byte[] bytes = withCrc(trim(buf));

        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), bytes));
        // 1 resync pulse at the packet timestamp + 5 pulses
        assertEquals(6, daoSession.getHeartPulseSampleDao().count());
        assertEquals(1, orderedStages().size());
    }

    @Test
    public void v5Packet0x13KeepsItsDataByte() {
        // Type 0x13 is only treated as data-less from version 6; earlier versions are unchanged
        final int bedTime = 1700000000;
        final int wakeupTime = bedTime + 30 * 60;

        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeFileId(out, 5, bedTime);
        out.write(0); // padding
        out.write(0x00);
        out.write(0x00);
        out.write(1); // isAwake
        writeIntLE(out, bedTime);
        writeIntLE(out, wakeupTime);
        out.write(new byte[17], 0, 17); // in-bed metadata
        final ByteBuffer packets = framedPacketBuffer();
        appendPacket(packets, bedTime * 1_000_000_000L, 0x13, 1, new byte[]{0x42});
        appendPacket(packets, bedTime * 1000L, 0x01, 3, new byte[]{100, 100, 100});
        appendStagePacket(packets, bedTime, new int[][]{{1, 30}});
        final byte[] packetBytes = trim(packets);
        out.write(packetBytes, 0, packetBytes.length);
        appendCrc(out);

        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(5, bedTime), out.toByteArray()));
        assertEquals(4, daoSession.getHeartPulseSampleDao().count());
        assertEquals(1, orderedStages().size());
    }

    // Smart Band 10 Pro: synthetic files that keep the structure of real captures (header bitmap,
    // always-present quality byte, packet order and framing, series slot grid, CRC32) with invented
    // values and dates in 2031.

    @Test
    public void v6Band10ProNightWithHrvOffHasQualityByteWithoutItsBit() throws IOException {
        // Bitmap C3 00 10, recorded with HRV measurement off: quality bit 3 is clear, yet the quality
        // byte is present. The 24-byte HRV block is present and all zero, and only bit 19 (HR) is set.
        final byte[] bytes = readResource("xiaomi-sleep-details-v6-synthetic-band10pro-hrv-off.bin");
        final int bedTime = 1931549040;
        final int wakeupTime = 1931573880; // 414 minutes later
        assertBand10ProSession(bytes, bedTime, wakeupTime, bedTime - 300, 15, 305, 98, 0, 11);
    }

    @Test
    public void v6Band10ProNightWithHrvOnAndSpo2Off() throws IOException {
        // Bitmap DF FF F4: HR series (bit 19, u8 every 60 s) and HRV series (bit 21, u16 every 600 s),
        // no SpO2 (bit 20). Three cumulative snapshots, the first one empty with a stale timestamp.
        final byte[] bytes = readResource("xiaomi-sleep-details-v6-synthetic-band10pro-hrv-on.bin");
        final int bedTime = 1931636640;
        final int wakeupTime = 1931663640; // 450 minutes later
        assertBand10ProSession(bytes, bedTime, wakeupTime, bedTime - 480, 22, 253, 93, 96, 8);
    }

    @Test
    public void v6Band10ProNapWithHrvSeriesAndNoStages() throws IOException {
        // Bitmap DF FF F4 with the quality bit set; one type 16 summary, one empty type 17 packet
        final byte[] bytes = readResource("xiaomi-sleep-details-v6-synthetic-band10pro-nap.bin");
        final int bedTime = 1931628720;
        final int wakeupTime = 1931630460; // 29 minutes later

        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), bytes));
        assertEquals(0, orderedStages().size());

        final XiaomiSleepTimeSample summary = singleSummary();
        assertEquals(bedTime * 1000L, summary.getTimestamp());
        assertEquals(Long.valueOf(wakeupTime * 1000L), summary.getWakeupTime());
        assertEquals(Long.valueOf((bedTime - 180) * 1000L), summary.getIntoBedTime());
        assertEquals(Integer.valueOf(29), summary.getTotalDuration());
        assertTrue(summary.getIsAwake());
    }

    @Test
    public void v6Band11FileWithQualityByteWithoutItsBit() throws IOException {
        // Smart Band 11, synthetic file by @mortzzzz (labelled "nap" by its author, invented values):
        // bitmap C0 FF FC, quality bit 3 clear but quality byte present, then the in-bed block, a
        // non-zero 24-byte HRV block and HR, SpO2 and HRV series. Derived from the original
        // sleep-v6-nap.bin by setting isAwake to 1 (the value of real final Band 11 files) and
        // appending the CRC32 that real files carry.
        final byte[] bytes = readResource("xiaomi-sleep-details-v6-synthetic-band11-nap.bin");
        final int bedTime = 1700000000;
        final int wakeupTime = 1700028800; // 480 minutes later

        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), bytes));

        final List<XiaomiSleepStageSample> stages = orderedStages();
        assertEquals(2, stages.size());
        assertEquals(bedTime * 1000L, stages.get(0).getTimestamp());
        assertEquals(Integer.valueOf(STAGE_LIGHT), stages.get(0).getStage());
        assertEquals((bedTime + 30 * 60) * 1000L, stages.get(1).getTimestamp());
        assertEquals(Integer.valueOf(STAGE_DEEP), stages.get(1).getStage());

        final XiaomiSleepTimeSample summary = singleSummary();
        assertEquals(bedTime * 1000L, summary.getTimestamp());
        assertEquals(Long.valueOf(wakeupTime * 1000L), summary.getWakeupTime());
        assertEquals(Long.valueOf(bedTime * 1000L), summary.getIntoBedTime());
        assertTrue(summary.getIsAwake());
        assertEquals(Integer.valueOf(480), summary.getTotalDuration());
        assertEquals(Integer.valueOf(240), summary.getLightSleepDuration());
        assertEquals(Integer.valueOf(90), summary.getDeepSleepDuration());
        assertEquals(Integer.valueOf(90), summary.getRemSleepDuration());
        assertEquals(Integer.valueOf(60), summary.getAwakeDuration());

        // One RR packet with three 1 s intervals
        assertEquals(4, daoSession.getHeartPulseSampleDao().count());

        final String state = persistedState();
        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), bytes));
        assertEquals(state, persistedState());
    }

    private void assertBand10ProSession(final byte[] bytes, final int bedTime, final int wakeupTime, final int goBedTime,
                                        final int stageCount, final long light, final long deep, final long rem,
                                        final long awake) {
        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), bytes));

        final List<XiaomiSleepStageSample> stages = orderedStages();
        assertEquals(stageCount, stages.size());
        assertEquals(bedTime * 1000L, stages.get(0).getTimestamp());

        final Map<Integer, Long> minutes = minutesByStage(stages, wakeupTime * 1000L);
        assertEquals(light, (long) minutes.getOrDefault(STAGE_LIGHT, 0L));
        assertEquals(deep, (long) minutes.getOrDefault(STAGE_DEEP, 0L));
        assertEquals(rem, (long) minutes.getOrDefault(STAGE_REM, 0L));
        assertEquals(awake, (long) minutes.getOrDefault(STAGE_AWAKE, 0L));
        assertEquals((wakeupTime - bedTime) / 60L, minutes.values().stream().mapToLong(Long::longValue).sum());

        final XiaomiSleepTimeSample summary = singleSummary();
        assertEquals(bedTime * 1000L, summary.getTimestamp());
        assertEquals(Long.valueOf(wakeupTime * 1000L), summary.getWakeupTime());
        assertEquals(Long.valueOf(goBedTime * 1000L), summary.getIntoBedTime());
        assertTrue(summary.getIsAwake());
        assertEquals(Integer.valueOf((int) (light + deep + rem)), summary.getTotalDuration());
        assertEquals(Integer.valueOf((int) light), summary.getLightSleepDuration());
        assertEquals(Integer.valueOf((int) deep), summary.getDeepSleepDuration());
        assertEquals(Integer.valueOf((int) rem), summary.getRemSleepDuration());
        assertEquals(Integer.valueOf((int) awake), summary.getAwakeDuration());

        final String state = persistedState();
        assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, bedTime), bytes));
        assertEquals(state, persistedState());
    }

    private XiaomiActivityFileId sleepFileId(final int version, final int timestampSeconds) {
        return new XiaomiActivityFileId(
                new Date(timestampSeconds * 1000L),
                8, // 15-minute blocks, CEST
                TYPE_ACTIVITY,
                SUBTYPE_SLEEP,
                DETAIL_SUMMARY,
                version
        );
    }

    private List<XiaomiSleepStageSample> orderedStages() {
        return daoSession.getXiaomiSleepStageSampleDao().queryBuilder()
                .orderAsc(XiaomiSleepStageSampleDao.Properties.Timestamp)
                .list();
    }

    private XiaomiSleepTimeSample singleSummary() {
        final List<XiaomiSleepTimeSample> summaries = daoSession.getXiaomiSleepTimeSampleDao()
                .queryBuilder()
                .list();
        assertEquals(1, summaries.size());
        return summaries.get(0);
    }

    /**
     * Imports the files in order into an empty database, then imports them again in the same order and
     * checks that nothing changed. Returns the persisted state.
     */
    private String importTwice(final byte[]... files) {
        daoSession.getXiaomiSleepTimeSampleDao().deleteAll();
        daoSession.getXiaomiSleepStageSampleDao().deleteAll();
        daoSession.getHeartPulseSampleDao().deleteAll();
        daoSession.getGenericRespiratoryRateSampleDao().deleteAll();
        daoSession.clear();

        for (final byte[] file : files) {
            assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, 1700000000), file));
        }
        final String state = persistedState();
        for (final byte[] file : files) {
            assertTrue(new SleepDetailsParser().parse(getContext(), gbDevice, sleepFileId(6, 1700000000), file));
        }
        assertEquals("reimport changed the persisted state", state, persistedState());
        return state;
    }

    /**
     * Every persisted summary, stage, heart pulse and respiratory rate row, in a deterministic order.
     */
    private String persistedState() {
        daoSession.clear();
        final StringBuilder sb = new StringBuilder();
        for (final XiaomiSleepTimeSample s : daoSession.getXiaomiSleepTimeSampleDao().queryBuilder()
                .orderAsc(XiaomiSleepTimeSampleDao.Properties.DeviceId, XiaomiSleepTimeSampleDao.Properties.Timestamp).list()) {
            sb.append("summary ").append(s.getDeviceId()).append(' ').append(s.getTimestamp())
                    .append(' ').append(s.getWakeupTime()).append(' ').append(s.getIntoBedTime())
                    .append(' ').append(s.getIsAwake()).append(' ').append(s.getTotalDuration())
                    .append(' ').append(s.getDeepSleepDuration()).append(' ').append(s.getLightSleepDuration())
                    .append(' ').append(s.getRemSleepDuration()).append(' ').append(s.getAwakeDuration()).append('\n');
        }
        for (final XiaomiSleepStageSample s : daoSession.getXiaomiSleepStageSampleDao().queryBuilder()
                .orderAsc(XiaomiSleepStageSampleDao.Properties.DeviceId, XiaomiSleepStageSampleDao.Properties.Timestamp).list()) {
            sb.append("stage ").append(s.getDeviceId()).append(' ').append(s.getTimestamp())
                    .append(' ').append(s.getStage()).append('\n');
        }
        for (final HeartPulseSample s : daoSession.getHeartPulseSampleDao().queryBuilder()
                .orderAsc(HeartPulseSampleDao.Properties.DeviceId, HeartPulseSampleDao.Properties.Timestamp).list()) {
            sb.append("pulse ").append(s.getDeviceId()).append(' ').append(s.getTimestamp()).append('\n');
        }
        for (final GenericRespiratoryRateSample s : daoSession.getGenericRespiratoryRateSampleDao().queryBuilder()
                .orderAsc(GenericRespiratoryRateSampleDao.Properties.DeviceId, GenericRespiratoryRateSampleDao.Properties.Timestamp).list()) {
            sb.append("respiratoryRate ").append(s.getDeviceId()).append(' ').append(s.getTimestamp())
                    .append(' ').append(s.getRespiratoryRate()).append('\n');
        }
        return sb.toString();
    }

    private void assertStageTimestamps(final int bedTime, final int... offsetsMinutes) {
        final List<XiaomiSleepStageSample> stages = orderedStages();
        assertEquals(offsetsMinutes.length, stages.size());
        for (int i = 0; i < offsetsMinutes.length; i++) {
            assertEquals("stage " + i, (bedTime + offsetsMinutes[i] * 60L) * 1000L, stages.get(i).getTimestamp());
        }
    }

    /**
     * Version 2 sleep stages file, as read by {@link SleepStagesParser}: phases are {offset from bedTime
     * in seconds, stored stage value}.
     */
    private static byte[] sleepStagesV2File(final int bedTime, final int wakeupTime, final int[][] phases) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeFileId(out, 2, bedTime);
        out.write(0); // padding
        out.write(new byte[]{(byte) 0xff, (byte) 0xff, 0, 0, 0, 0, 0}, 0, 7); // unknown
        final int minutes = (wakeupTime - bedTime) / 60;
        out.write(minutes & 0xff); // sleep duration, u16
        out.write((minutes >> 8) & 0xff);
        writeIntLE(out, bedTime);
        writeIntLE(out, wakeupTime);
        out.write(new byte[3], 0, 3); // unknown
        out.write(new byte[8], 0, 8); // deep, light, REM and awake durations
        out.write(0); // unknown
        for (final int[] phase : phases) {
            writeIntLE(out, bedTime + phase[0]);
            out.write(phase[1]);
        }
        appendCrc(out);
        return out.toByteArray();
    }

    private static void assertStagesEqual(final List<XiaomiSleepStageSample> expected, final List<XiaomiSleepStageSample> actual) {
        assertEquals(expected.size(), actual.size());
        for (int i = 0; i < expected.size(); i++) {
            assertEquals("timestamp " + i, expected.get(i).getTimestamp(), actual.get(i).getTimestamp());
            assertEquals("stage " + i, expected.get(i).getStage(), actual.get(i).getStage());
        }
    }

    private static void assertSummaryEqual(final XiaomiSleepTimeSample expected, final XiaomiSleepTimeSample actual) {
        assertEquals(expected.getTimestamp(), actual.getTimestamp());
        assertEquals(expected.getWakeupTime(), actual.getWakeupTime());
        assertEquals(expected.getIntoBedTime(), actual.getIntoBedTime());
        assertEquals(expected.getIsAwake(), actual.getIsAwake());
        assertEquals(expected.getTotalDuration(), actual.getTotalDuration());
        assertEquals(expected.getDeepSleepDuration(), actual.getDeepSleepDuration());
        assertEquals(expected.getLightSleepDuration(), actual.getLightSleepDuration());
        assertEquals(expected.getRemSleepDuration(), actual.getRemSleepDuration());
        assertEquals(expected.getAwakeDuration(), actual.getAwakeDuration());
    }

    private static Map<Integer, Long> minutesByStage(final List<XiaomiSleepStageSample> stages, final long wakeupTimeMs) {
        final Map<Integer, Long> minutes = new HashMap<>();
        for (int i = 0; i < stages.size(); i++) {
            final long start = stages.get(i).getTimestamp();
            final long end = (i + 1 < stages.size()) ? stages.get(i + 1).getTimestamp() : wakeupTimeMs;
            assertTrue("stages must be contiguous, gap at index " + i, end >= start);
            minutes.merge(stages.get(i).getStage(), (end - start) / 60000L, Long::sum);
        }
        return minutes;
    }

    private static byte[] readResource(final String name) throws IOException {
        try (final InputStream in = SleepDetailsParserTest.class.getResourceAsStream("/" + name)) {
            assertNotNull("missing test resource " + name, in);
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            final byte[] chunk = new byte[8192];
            int read;
            while ((read = in.read(chunk)) != -1) {
                out.write(chunk, 0, read);
            }
            return out.toByteArray();
        }
    }

    private static byte[] v6File(final int bedTime, final int wakeupTime, final int isAwake, final int[][] words) {
        final ByteBuffer buf = v6Header(bedTime, wakeupTime, isAwake);
        buf.order(ByteOrder.LITTLE_ENDIAN);
        buf.putShort((short) 60); // heart-rate unit
        buf.putShort((short) 4); // heart-rate count
        buf.putInt(bedTime + 60); // firstRecordTime
        buf.put(new byte[]{70, 72, 68, 71}); // heart-rate samples
        appendStagePacket(buf, bedTime, words);
        final byte[] bytes = trim(buf);
        return withCrc(bytes);
    }

    /**
     * Summary-only file, as sent for naps and short sleeps: a type 16 summary and an empty type 17 packet.
     */
    private static byte[] v6SummaryOnlyFile(final int bedTime, final int wakeupTime, final int isAwake, final int sleepMinutes) {
        final ByteBuffer buf = v6Header(bedTime, wakeupTime, isAwake);
        buf.order(ByteOrder.LITTLE_ENDIAN);
        buf.putShort((short) 60); // heart-rate unit
        buf.putShort((short) 0); // heart-rate count
        appendSummaryPacket(buf, bedTime - 40000, sleepMinutes, 0, 0, 0, 0, 0x01);
        appendStagePacket(buf, bedTime - 40000, new int[0][]);
        return withCrc(trim(buf));
    }

    private static ByteBuffer v6Header(final int bedTime, final int wakeupTime, final int isAwake) {
        return v6Header(bedTime, wakeupTime, isAwake, (byte) 0x10);
    }

    private static ByteBuffer v6Header(final int bedTime, final int wakeupTime, final int isAwake, final byte headerByte2) {
        return v6Header(bedTime, wakeupTime, isAwake, (byte) 0x00, headerByte2, new byte[24]);
    }

    private static ByteBuffer v6Header(final int bedTime, final int wakeupTime, final int isAwake,
                                       final byte headerByte1, final byte headerByte2, final byte[] block24) {
        final ByteBuffer buf = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(bedTime); // fileId timestamp
        buf.put((byte) 8); // timezone, 15-minute blocks
        buf.put((byte) 6); // version
        buf.put((byte) 0x21); // activity / sleep / summary
        buf.put((byte) 0); // padding
        // 3-byte section bitmask:
        // byte 0: 0xdf (bit 3 sleep quality set)
        // byte 1: headerByte1 (bits 8..15, 24-byte block fields; 0x00 on the Watch S5)
        // byte 2: headerByte2 (bits 16..18 block fields, bit 19 heart rate = 0x10, bit 20 SpO2 = 0x08,
        //         bit 21 u16 series = 0x04, bit 22 unknown series = 0x02)
        buf.put((byte) 0xdf);
        buf.put(headerByte1);
        buf.put(headerByte2);
        buf.put((byte) isAwake);
        buf.putInt(bedTime);
        buf.putInt(wakeupTime);
        buf.put((byte) 80); // sleep quality, consumed when bit 3 is set
        buf.put((byte) 100); // sleep efficiency
        buf.putInt(0); // sleep latency
        buf.putInt(wakeupTime - bedTime); // in-bed duration
        buf.putInt(bedTime); // goBedTime (intoBedTime)
        buf.putInt(wakeupTime); // leaveBedTime
        buf.put(block24); // 24-byte block, all zeros on the Watch S5
        return buf;
    }

    private static void appendStagePacket(final ByteBuffer buf, final long packetTimestampSeconds, final int[][] words) {
        buf.put((byte) 0xfb);
        buf.put((byte) 0xfa);
        buf.put((byte) 0xfc);
        buf.put((byte) 0xff); // magic
        buf.put((byte) 0x11); // header length
        buf.order(ByteOrder.LITTLE_ENDIAN);
        buf.putLong(packetTimestampSeconds); // seconds for type 17
        buf.put((byte) 1); // parity
        buf.put((byte) 17); // stages
        buf.order(ByteOrder.BIG_ENDIAN);
        buf.putShort((short) (words.length * 2)); // data length
        for (final int[] word : words) {
            buf.putShort((short) ((word[0] << 12) | word[1]));
        }
        buf.order(ByteOrder.LITTLE_ENDIAN);
    }

    private static void appendPacket(final ByteBuffer buf, final long timestamp, final int type, final int dataLength, final byte[] data) {
        buf.put((byte) 0xfb);
        buf.put((byte) 0xfa);
        buf.put((byte) 0xfc);
        buf.put((byte) 0xff); // magic
        buf.put((byte) 0x11); // header length
        buf.order(ByteOrder.LITTLE_ENDIAN);
        buf.putLong(timestamp);
        buf.put((byte) 1); // parity
        buf.put((byte) type);
        buf.order(ByteOrder.BIG_ENDIAN);
        buf.putShort((short) dataLength);
        buf.put(data);
        buf.order(ByteOrder.LITTLE_ENDIAN);
    }

    private static void appendSummaryPacket(final ByteBuffer buf, final long packetTimestampSeconds, final int sleep,
                                            final int awake, final int light, final int rem, final int deep, final int flags) {
        final ByteBuffer data = ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN);
        data.put((byte) 0x10); // sleep index 1, no wake
        data.putShort((short) sleep);
        data.putShort((short) awake);
        data.putShort((short) light);
        data.putShort((short) rem);
        data.putShort((short) deep);
        data.put((byte) flags);
        data.put((byte) 0);
        appendPacket(buf, packetTimestampSeconds, 16, 13, data.array());
    }

    private static ByteBuffer framedPacketBuffer() {
        return ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static byte[] trim(final ByteBuffer buf) {
        final byte[] bytes = new byte[buf.position()];
        buf.rewind();
        buf.get(bytes);
        return bytes;
    }

    private static byte[] withCrc(final byte[] bytes) {
        final CRC32 crc = new CRC32();
        crc.update(bytes);
        final ByteBuffer buf = ByteBuffer.allocate(bytes.length + 4).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(bytes);
        buf.putInt((int) crc.getValue());
        return buf.array();
    }

    private static void appendCrc(final ByteArrayOutputStream out) {
        final byte[] bytes = out.toByteArray();
        final CRC32 crc = new CRC32();
        crc.update(bytes);
        writeIntLE(out, (int) crc.getValue());
    }

    private static void writeFileId(final ByteArrayOutputStream out, final int version, final int timestamp) {
        writeIntLE(out, timestamp);
        out.write(8); // timezone
        out.write(version);
        out.write(0x21); // activity / sleep / summary
    }

    private static void writeIntLE(final ByteArrayOutputStream out, final int value) {
        out.write(value & 0xff);
        out.write((value >> 8) & 0xff);
        out.write((value >> 16) & 0xff);
        out.write((value >> 24) & 0xff);
    }
}
