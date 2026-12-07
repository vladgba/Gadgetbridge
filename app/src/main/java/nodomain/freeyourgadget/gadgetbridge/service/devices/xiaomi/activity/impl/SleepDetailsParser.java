/*  Copyright (C) 2023-2024 José Rebelo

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

import android.content.Context;
import android.widget.Toast;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import nodomain.freeyourgadget.gadgetbridge.GBApplication;
import nodomain.freeyourgadget.gadgetbridge.database.DBHandler;
import nodomain.freeyourgadget.gadgetbridge.database.DBHelper;
import nodomain.freeyourgadget.gadgetbridge.devices.HeartPulseSampleProvider;
import nodomain.freeyourgadget.gadgetbridge.devices.GenericRespiratoryRateSampleProvider;
import nodomain.freeyourgadget.gadgetbridge.devices.XiaomiSleepStageSampleProvider;
import nodomain.freeyourgadget.gadgetbridge.devices.XiaomiSleepTimeSampleProvider;
import nodomain.freeyourgadget.gadgetbridge.entities.DaoSession;
import nodomain.freeyourgadget.gadgetbridge.entities.Device;
import nodomain.freeyourgadget.gadgetbridge.entities.HeartPulseSample;
import nodomain.freeyourgadget.gadgetbridge.entities.User;
import nodomain.freeyourgadget.gadgetbridge.entities.GenericRespiratoryRateSample;
import nodomain.freeyourgadget.gadgetbridge.entities.XiaomiSleepStageSample;
import nodomain.freeyourgadget.gadgetbridge.entities.XiaomiSleepStageSampleDao;
import nodomain.freeyourgadget.gadgetbridge.entities.XiaomiSleepTimeSample;
import nodomain.freeyourgadget.gadgetbridge.entities.XiaomiSleepTimeSampleDao;
import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice;
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.XiaomiActivityFileId;
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.XiaomiActivityParser;
import nodomain.freeyourgadget.gadgetbridge.util.GB;

public class SleepDetailsParser extends XiaomiActivityParser {
    private static final Logger LOG = LoggerFactory.getLogger(SleepDetailsParser.class);

    private int stagePacketsOffset = -1;

    /**
     * Package-private for unit tests: returns the buffer position reached after parsing all
     * header sections (metadata, extended header, optional sample series) and immediately prior
     * to parsing stage packets. Instance-scoped; not thread-shared.
     */
    int getStagePacketsOffset() {
        return stagePacketsOffset;
    }

    @Override
    public boolean parse(final Context context, final GBDevice gbDevice, final XiaomiActivityFileId fileId, final byte[] bytes) {
        // Seems to come both as DetailType.DETAILS (version 2) and DetailType.SUMMARY (version 4, 5, 6)
        final int version = fileId.getVersion();
        final int headerSize;
        switch (version) {
            case 1:
            case 2:
            case 3:
            case 4:
                headerSize = 1;
                break;
            case 5:
                headerSize = 2;
                break;
            case 6:
                headerSize = 3;
                break;
            default:
                LOG.warn("Unknown sleep details version {}", fileId.getVersion());
                return false;
        }

        // Current offset in the header, which only advances if we process a field available in the version
        int headerIdx = 0;

        final ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        buf.get(new byte[7]); // skip fileId bytes
        final byte fileIdPadding = buf.get();
        if (fileIdPadding != 0) {
            LOG.warn("Expected 0 padding after fileId, got {} - parsing might fail", fileIdPadding);
        }

        final byte[] header = new byte[headerSize];
        buf.get(header);

        // 0/1 - more correctly this would be !isSleepFinish. In version 6 it is 1 in all 50 Watch S5
        // files and in all 3 Smart Band 10 Pro files reported, and in 16 of 17 Smart Band 11 files
        // (naps included). The cause of the one 0 is unknown (maybe a file fetched before the end of
        // the night), so 0 is still handled as a checkpoint below.
        final int isAwake = buf.get() & 0xff;
        headerIdx++;

        final int bedTime = buf.getInt();
        headerIdx++;

        final int wakeupTime = buf.getInt();
        headerIdx++;

        long intoBedTime = -1;

        int sleepQuality = -1;
        if (fileId.getVersion() >= 4) {
            // In version 6 the quality byte is always present, even when its header bit 3 is clear:
            // seen on a Smart Band 11 and on a Smart Band 10 Pro night recorded with HRV measurement
            // off (bitmap C3 00 10). Skipping it shifted the rest of the header by one byte.
            // Versions 4 and 5 keep reading it only when the bit is set.
            if (version >= 6 || validData(header, headerIdx)) {
                sleepQuality = buf.get() & 0xff;
            }
            headerIdx++;
        }

        // note on RR-intervals (msg type 1) on Xiaomi band 9, FW 2.3.93, HW M2345B1:
        //
        // the band collects RR interval in groups of ~10 minutes, which are then sent as msg type 1
        // along with an associated RTC timestamp. RTC timestamp jitter and drift of up to
        // +/-several seconds was observed, compared to the sum of intervals in a given msg.
        //
        // In order to preserve RR-interval continuity throughout the entire duration of sleep, as
        // is necessary for breath-detection algorithm, and to avoid negative or impossibly large
        // (false) RR intervals, we maintain an running timestamp of last heart pulse.
        // While processing msgs, in case the detected jitter is too large, the running timestamp
        // is reset to the current msg timestamp.
        long lastHeartPulseTimestamp = 0;  // tracks the true timestamp of last heart pulse across the jittery 10-minute segments

        LOG.debug("Sleep sample: bedTime: {}, wakeupTime: {}, isAwake: {}", bedTime, wakeupTime, isAwake);

        final List<XiaomiSleepTimeSample> summaries = new ArrayList<>();

        XiaomiSleepTimeSample sample = new XiaomiSleepTimeSample();
        sample.setTimestamp(bedTime * 1000L);
        sample.setWakeupTime(wakeupTime * 1000L);
        sample.setIsAwake(isAwake == 1);

        if (fileId.getVersion() >= 5) {
            // 17 bytes of in-bed metadata. Checked on 50 version 6 files from a Watch S5:
            //   u8      sleep efficiency in %, floor(100 * sleep minutes / in-bed duration) (48 of 50 files)
            //   u32 LE  sleep latency in seconds, bedTime - goBedTime (48 of 50 files)
            //   u32 LE  in-bed duration in seconds, wakeupTime - goBedTime
            //   u32 LE  goBedTime, when the user went to bed (before falling asleep)
            //   u32 LE  leaveBedTime, equal to wakeupTime
            // Version 5 uses the same 17 bytes; only the in-bed duration was checked there.
            if (buf.remaining() < 17) {
                LOG.warn("Truncated sleep details version {} metadata header", fileId.getVersion());
                return false;
            }
            final int sleepEfficiency = buf.get() & 0xff;
            final int sleepLatency = buf.getInt();
            final int inBedDuration = buf.getInt();
            final int goBedTime = buf.getInt();
            final int leaveBedTime = buf.getInt();
            intoBedTime = goBedTime * 1000L;
            sample.setIntoBedTime(intoBedTime);
            if (version == 5) {
                headerIdx += 5; // In v5 (2-byte header), Heart rate is at bit 9
            }
        }

        if (version >= 6) {
            // 24 bytes, always present in version 6. Decoded on other Xiaomi devices (Smart Band 11,
            // Smart Band 10 Pro) as a nightly HRV summary flagged by header bits 8..18. On the Watch S5
            // those bits are clear and the 24 bytes are all zero (50 of 50 files). Not parsed.
            // Reported on one Smart Band 10 Pro night: the average equals the HRV value the band
            // shows, and median, P10, P90, max and min are the rounded statistics of the bit 21
            // series. All zero in its nap and in its night recorded with HRV measurement off.
            if (buf.remaining() < 24) {
                LOG.warn("Truncated sleep details version 6 extended header");
                return false;
            }
            buf.get(new byte[24]);

            // Optional sample series, present only when their header bit is set:
            //   bit 19: heart rate, u8 per sample (checked on the Watch S5)
            //   bit 20: SpO₂, u8 per sample (reported on the Smart Band 11, never set on the Watch S5)
            //   bit 21: u16 per sample, reported as an HRV series on the Smart Band 11 and Smart Band 10 Pro,
            //           never set on the Watch S5
            if (validData(header, 19) && !skipV6SampleSeries(buf, 1, "Heart rate")) {
                return false;
            }
            if (validData(header, 20) && !skipV6SampleSeries(buf, 1, "SpO₂")) {
                return false;
            }
            if (validData(header, 21) && !skipV6SampleSeries(buf, 2, "Bit 21")) {
                return false;
            }
            // Bits 22 and 23 have not been seen set on any device (bit 22 might be snore samples),
            // so their size is unknown: leave them to the packet header scan below.
            if (validData(header, 22) || validData(header, 23)) {
                LOG.debug("Unknown sleep details version 6 sample series in header {}", GB.hexdump(header));
            }
        } else {
            // Heart rate samples
            if (validData(header, headerIdx)) {
                LOG.debug("Heart rate samples from offset {}", Integer.toHexString(buf.position()));
                final int unit = buf.getShort(); // Time unit (i.e sample rate)
                final int count = buf.getShort();

                if (count > 0) {
                    // If version is less than 2 firstRecordTime is bedTime
                    if (fileId.getVersion() >= 2) {
                        final int firstRecordTime = buf.getInt();
                    }

                    // Skip count samples - each sample is a u8
                    //   timestamp of each sample is firstRecordTime + (unit * index)
                    buf.position(buf.position() + count);
                }
            }
            headerIdx++;

            // SpO2 samples
            if (validData(header, headerIdx)) {
                LOG.debug("SpO₂ samples from offset {}", Integer.toHexString(buf.position()));
                final int unit = buf.getShort(); // Time unit (i.e sample rate)
                final int count = buf.getShort();

                if (count > 0) {
                    // If version is less than 2 firstRecordTime is bedTime
                    if (fileId.getVersion() >= 2) {
                        final int firstRecordTime = buf.getInt();
                    }

                    // Skip count samples - each sample is a u8
                    //   timestamp of each sample is firstRecordTime + (unit * index)
                    buf.position(buf.position() + count);
                }
            }
            headerIdx++;

            // snore samples
            if (fileId.getVersion() >= 3) {
                if (validData(header, headerIdx)) {
                    LOG.debug("Snore level samples from offset {}", Integer.toHexString(buf.position()));
                    final int unit = buf.getShort(); // Time unit (i.e sample rate)
                    final int count = buf.getShort();

                    if (count > 0) {
                        // If version is less than 2 firstRecordTime is bedTime
                        if (fileId.getVersion() >= 2) {
                            final int firstRecordTime = buf.getInt();
                        }

                        // Skip count samples - each sample is a float
                        //   timestamp of each sample is firstRecordTime + (unit * index)
                        buf.position(buf.position() + count * 4);
                    }
                }
                headerIdx++;
            }
        }

        final Map<Long, List<XiaomiSleepStageSample>> sessionStages = new LinkedHashMap<>();
        final Map<Long, Long> sessionDurations = new LinkedHashMap<>();
        final List<HeartPulseSample> heartPulseSamples = new ArrayList<>();
        final List<GenericRespiratoryRateSample> respiratoryRateSamples = new ArrayList<>();
        stagePacketsOffset = buf.position();
        LOG.debug("Sleep stage packets from offset {}", Integer.toHexString(buf.position()));

        // Do not crash if we face a buffer underflow, as the next parsing is not 100% fool-proof,
        // and we still want to persist whatever we got so far
        boolean stagesParseFailed = false;
        try {
            while (buf.remaining() >= 17) {
                if (!readStagePacketHeader(buf)) {
                    break;
                }

                final int headerLen = buf.get() & 0xFF; // this seems to always be 17

                // This timestamp is kind of weird, is seems to sometimes be in seconds
                // and other times in nanoseconds. Message types 16 and 17 are in seconds
                final long ts = buf.getLong();
                final int parity = buf.get() & 0xFF; // sum of stage bit count should be uneven
                final int type = buf.get() & 0xFF;
                final int dataLen = ((buf.get() & 0xFF) << 8) | (buf.get() & 0xFF);

                // Known types:
                //  - acc_unk = 0,
                //  - ppg_unk = 1,
                //  - fall_asleep = 2,
                //  - wake_up = 3,
                //  - switch_ts_unk1 = 12,
                //  - switch_ts_unk2 = 13,
                //  - Summary = 16,
                //  - Stages = 17

                // In version 6, type 0x13 declares a data length of 1 but carries no data (50 Watch S5 files
                // only align on the next packet when it is skipped). Not observed in earlier versions.
                if (type == 0x2 || type == 0x3 || type == 0x9 || type == 0xc || type == 0xd || type == 0xe || type == 0xf || type == 0x12
                        || (version >= 6 && type == 0x13)) {
                    // the bytes reserved for the data length are believed to be flags, as they
                    // do not actually have any data following the headers
                    continue;
                }

                final byte[] data = new byte[dataLen];
                buf.get(data);

                final ByteBuffer dataBuf = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN);

                if (type == 1) {
                    // RR intervals: https://en.wikipedia.org/wiki/RR_interval
                    // add first heartbeat before intervals, if necessary
                    if (Math.abs(lastHeartPulseTimestamp - ts) > 30000) {  // 30 seconds
                        // we drifted too far from RTC timestamp, or this is the very first sample:
                        lastHeartPulseTimestamp = ts;  // resync
                        final HeartPulseSample heartPulseSample = new HeartPulseSample();
                        heartPulseSample.setTimestamp(lastHeartPulseTimestamp);
                        heartPulseSamples.add(heartPulseSample);
                    }
                    // add heartbeats after intervals
                    while (dataBuf.position() < dataBuf.limit()) {
                        final int delta = dataBuf.get() & 0xff;  // delta is in 10msec units
                        lastHeartPulseTimestamp += 10 * delta;  // convert to 1msec units for timestamps
                        final HeartPulseSample heartPulseSample = new HeartPulseSample();
                        heartPulseSample.setTimestamp(lastHeartPulseTimestamp);
                        heartPulseSamples.add(heartPulseSample);
                    }
                } else if (type == 16) {
                    final int data_0 = dataBuf.get() & 0xFF;
                    final int sleep_index = data_0 >> 4;
                    final int wake_count = data_0 & 0x0F;

                    final int sleep_duration = dataBuf.getShort() & 0xFFFF;
                    final int wake_duration  = dataBuf.getShort() & 0xFFFF;
                    final int light_duration = dataBuf.getShort() & 0xFFFF;
                    final int rem_duration   = dataBuf.getShort() & 0xFFFF;
                    final int deep_duration  = dataBuf.getShort() & 0xFFFF;

                    final int data_1 = dataBuf.get() & 0xFF;
                    // bit flags; observed values 0x05 / 0x06 in v5 bins
                    final boolean has_rem = (data_1 & 0x10) != 0;
                    final boolean has_stage = (data_1 & 0x04) != 0;

                    // Could probably be an "awake" duration after sleep
                    final int unk_duration_minutes = dataBuf.get() & 0xFF;

                    if (sample == null) {
                        sample = new XiaomiSleepTimeSample();
                        if (intoBedTime > 0) {
                            sample.setIntoBedTime(intoBedTime);
                        }
                    }

                    sample.setTimestamp(bedTime * 1000L);
                    sample.setWakeupTime(wakeupTime * 1000L);
                    sample.setIsAwake(isAwake == 1);
                    sample.setTotalDuration(sleep_duration);
                    sample.setDeepSleepDuration(deep_duration);
                    sample.setLightSleepDuration(light_duration);
                    sample.setRemSleepDuration(rem_duration);
                    sample.setAwakeDuration(wake_duration);

                    // FIXME: This is an array, but we end up persisting only the last sample, since
                    //        the timestamp is the primary key
                    summaries.add(sample);
                    sample = null;
                } else if (type == 17) { // Stages
                    final List<XiaomiSleepStageSample> packetStages = new ArrayList<>();
                    long currentTime = ts * 1000;
                    for (int i = 0; i < dataLen / 2; i++) {
                        // when the change to the phase occurs
                        final int val = dataBuf.getShort() & 0xFFFF;

                        final int stage = val >> 12;
                        final int offsetMinutes = val & 0xFFF;

                        final XiaomiSleepStageSample stageSample = new XiaomiSleepStageSample();
                        stageSample.setTimestamp(currentTime);
                        stageSample.setStage(decodeStage(stage));
                        packetStages.add(stageSample);

                        currentTime += offsetMinutes * 60000;
                    }

                    // A type 17 packet is a full snapshot from the session start timestamp `ts`.
                    // When multiple type 17 packets are present for the same session (intermediate
                    // progress checkpoints emitted during sleep), later snapshots cover longer durations
                    // and may revise earlier boundary classifications (e.g. merging phases, which can
                    // reduce the segment count despite covering a longer duration).
                    // Prefer the snapshot covering the longest duration; if durations are equal, keep
                    // the later packet in the stream as it represents the watch's latest consolidation.
                    // Empty type 17 packets are ignored: their timestamp can be stale (on a Smart Band
                    // 10 Pro, the bedtime of the previous night, also in nap files).
                    if (!packetStages.isEmpty()) {
                        final long packetDurationMs = currentTime - (ts * 1000L);
                        final Long previousDurationMs = sessionDurations.get(ts);
                        if (previousDurationMs == null || packetDurationMs >= previousDurationMs) {
                            sessionStages.put(ts, packetStages);
                            sessionDurations.put(ts, packetDurationMs);
                        }
                    }
                } else if (type == 0xa) {
                    // Per-sample sleep readouts: 4 bytes per record.
                    //   off 0  u8  motion intensity or PPG amplitude (range 0..254, mean ~116)
                    //   off 1  u8  breathing rate in brpm (only slot used)
                    //   off 2  u8  noisy PPG-derived value; looks like a raw instantaneous
                    //              estimate used internally for the brpm calculation, not
                    //              a usable HR readout - persisting would add noise without resolution
                    //   off 3  u8  quality flag (observed: 0 dominant, 16 / 32 frequent, 1 / 17 rare)
                    // Packets emit every 10 minutes and `ts` is in nanoseconds (not seconds).
                    // The N records in a packet are distributed across the 10-min window
                    // ending at the packet's `ts`; sub-minute timestamps are not embedded,
                    // so records are spaced evenly across that window.
                    final int recordCount = dataLen / 4;
                    if (recordCount > 0) {
                        final long packetEndMs = Math.round(ts / 1_000_000.0);
                        final long windowMs = 10L * 60L * 1000L;
                        final long windowStartMs = packetEndMs - windowMs;
                        for (int i = 0; i < recordCount; i++) {
                            dataBuf.get(); // slot 0 (motion/amplitude) - see comment above
                            final int rate = dataBuf.get() & 0xff;
                            dataBuf.get(); // slot 2 (noisy PPG-derived value) - see comment above
                            dataBuf.get(); // slot 3 (quality flag) - see comment above

                            // Skip implausible values: brpm must be in 1..40 to count as a real reading.
                            if (rate < 1 || rate > 40) {
                                continue;
                            }

                            final long recordTs = windowStartMs
                                    + ((long) (i + 1) * windowMs) / (recordCount + 1);

                            final GenericRespiratoryRateSample rrSample = new GenericRespiratoryRateSample();
                            rrSample.setTimestamp(recordTs);
                            rrSample.setRespiratoryRate(rate);
                            respiratoryRateSamples.add(rrSample);
                        }
                    }
                } else if (type == 0x65) {
                    // Sentinel/manifest packet. Appears exactly once per file. Body is
                    // consistently the 4-byte sequence `01 02 07 04` across all sampled v5 files.
                    LOG.debug("Sleep details sentinel packet 0x65 body {}", GB.hexdump(data));
                }
            }
        } catch (final BufferUnderflowException e) {
            LOG.warn("Buffer underflow while parsing sleep stages...", e);
            stagesParseFailed = true;
        }

        if (summaries.isEmpty()) {
            // We did not manage to find sleep stage samples - ensure we at least persist the base one
            summaries.add(sample);
        }

        // Stages are only applied from fully parsed files. Summaries are persisted even when the file has
        // no stages: short sleeps and naps only carry a type 16 summary (12 of 50 Watch S5 files), and
        // earlier versions always persisted the summary. The file was already acknowledged on the device
        // before parsing (XiaomiActivityFileFetcher), so data not persisted here is not sent again.
        final Map<Long, List<XiaomiSleepStageSample>> stagesBySession = stagesParseFailed
                ? new LinkedHashMap<>()
                : sessionStages;

        boolean persistSuccess = !stagesParseFailed;

        // Save summary and stage samples atomically
        try (DBHandler handler = GBApplication.acquireDB()) {
            final DaoSession session = handler.getDaoSession();

            session.runInTx(() -> {
                final Device device = DBHelper.getDevice(gbDevice, session);
                final XiaomiSleepTimeSampleProvider summaryProvider = new XiaomiSleepTimeSampleProvider(gbDevice, session);
                final Set<Long> acceptedSessions = new HashSet<>();
                final Map<Long, Long> previousWakeupTimes = new LinkedHashMap<>();

                for (final XiaomiSleepTimeSample summary : summaries) {
                    summary.setDevice(device);
                    summary.setUser(DBHelper.getUser(session));

                    final long sessionBedTime = summary.getTimestamp();
                    final boolean hasStages = stagesBySession.containsKey(sessionBedTime / 1000L);

                    // Check for existing session with same bedtime
                    final List<XiaomiSleepTimeSample> existingSamples = summaryProvider.getAllSamples(sessionBedTime, sessionBedTime);
                    if (!existingSamples.isEmpty()) {
                        final XiaomiSleepTimeSample existingSample = existingSamples.get(0);
                        final boolean existingIsFinished = Boolean.TRUE.equals(existingSample.getIsAwake());
                        final boolean newIsFinished = Boolean.TRUE.equals(summary.getIsAwake());

                        // A summary without stages leaves the stored stages untouched: they are neither
                        // deleted nor extended. It may only replace a checkpoint (isAwake = 0) whose
                        // window it contains, so that the stored stages stay inside the session window.
                        // A finalized session with stages is kept: nothing in the files tells whether
                        // a finalized summary without stages is newer than the one backed by stages.
                        if (!hasStages && hasStoredStages(session, device, existingSample)) {
                            final boolean containsExistingWindow = existingSample.getWakeupTime() != null
                                    && summary.getWakeupTime() != null
                                    && summary.getWakeupTime() >= existingSample.getWakeupTime();
                            if (existingIsFinished || !containsExistingWindow) {
                                LOG.warn("Ignoring sleep summary without stages - existing session at {} has stages", sessionBedTime);
                                continue;
                            }
                        }
                        // If existing session is already finalized and the incoming update is an unfinalized checkpoint, reject
                        if (existingIsFinished && !newIsFinished) {
                            LOG.warn("Ignoring sleep update - existing session is already finalized ({})", existingSample.getWakeupTime());
                            continue;
                        }
                        // If both are unfinalized checkpoints and existing covers a later wakeup time, reject older incoming file
                        if (!existingIsFinished && !newIsFinished && existingSample.getWakeupTime() != null
                                && summary.getWakeupTime() != null && existingSample.getWakeupTime() > summary.getWakeupTime()) {
                            LOG.warn("Ignoring sleep checkpoint - existing checkpoint covers later wakeup ({})", existingSample.getWakeupTime());
                            continue;
                        }

                        if (existingSample.getWakeupTime() != null) {
                            previousWakeupTimes.put(sessionBedTime, existingSample.getWakeupTime());
                        }
                    }

                    // In the Xiaomi protocol, each sleep session is permanently identified by its fileId
                    // timestamp (bedTime). Cross-file bedtime revisions are not observed in real captures;
                    // session matching and cleanup are strictly scoped to sessionBedTime.
                    summaryProvider.addSample(summary);
                    acceptedSessions.add(sessionBedTime);
                }

                final List<XiaomiSleepStageSample> stagesToPersist = new ArrayList<>();

                for (final Map.Entry<Long, List<XiaomiSleepStageSample>> entry : stagesBySession.entrySet()) {
                    final List<XiaomiSleepStageSample> sList = entry.getValue();
                    final long start = sList.get(0).getTimestamp();
                    // Only update stages for sessions that were accepted (not older/rejected intermediate files)
                    if (!acceptedSessions.contains(start)) {
                        LOG.warn("Skipping sleep stages for rejected/older session at {}", start);
                        continue;
                    }

                    final Long durationMs = sessionDurations.get(entry.getKey());
                    long end = (durationMs != null && durationMs > 0) ? (start + durationMs) : (sList.get(sList.size() - 1).getTimestamp() + 1);
                    if (wakeupTime > 0 && wakeupTime * 1000L > start) {
                        end = Math.max(end, wakeupTime * 1000L);
                    }
                    final Long prevWakeup = previousWakeupTimes.get(start);
                    if (prevWakeup != null && prevWakeup > start) {
                        end = Math.max(end, prevWakeup);
                    }

                    session.getXiaomiSleepStageSampleDao().queryBuilder()
                            .where(
                                    XiaomiSleepStageSampleDao.Properties.DeviceId.eq(device.getId()),
                                    XiaomiSleepStageSampleDao.Properties.Timestamp.ge(start),
                                    XiaomiSleepStageSampleDao.Properties.Timestamp.lt(end)
                            )
                            .buildDelete()
                            .executeDeleteWithoutDetachingEntities();

                    stagesToPersist.addAll(sList);
                }

                if (!stagesToPersist.isEmpty()) {
                    final XiaomiSleepStageSampleProvider stageSampleProvider = new XiaomiSleepStageSampleProvider(gbDevice, session);
                    if (!stageSampleProvider.persistSamples(stagesToPersist, context)) {
                        throw new IllegalStateException("Failed to persist sleep stage samples");
                    }
                }
            });
        } catch (final Exception e) {
            GB.toast(context, "Error saving sleep data", Toast.LENGTH_LONG, GB.ERROR);
            LOG.error("Error saving sleep data", e);
            persistSuccess = false;
        }

        // Save the heart pulse samples
        try (DBHandler handler = GBApplication.acquireDB()) {
            final DaoSession session = handler.getDaoSession();

            final HeartPulseSampleProvider sampleProvider = new HeartPulseSampleProvider(gbDevice, session);

            sampleProvider.persistSamples(heartPulseSamples, context);
        } catch (final Exception e) {
            GB.toast(context, "Error saving heart pulse samples", Toast.LENGTH_LONG, GB.ERROR);
            LOG.error("Error saving heart pulse samples", e);
            persistSuccess = false;
        }

        if (!respiratoryRateSamples.isEmpty()) {
            try (DBHandler handler = GBApplication.acquireDB()) {
                final DaoSession session = handler.getDaoSession();
                new GenericRespiratoryRateSampleProvider(gbDevice, session)
                        .persistSamples(respiratoryRateSamples, context);
            } catch (final Exception e) {
                LOG.error("Error acquiring db for sleep respiratory rate samples", e);
                persistSuccess = false;
            }
        }

        return persistSuccess;
    }

    /**
     * Skips one optional version 6 sample series: u16 time unit, u16 sample count and, when the
     * count is not zero, a u32 first record timestamp followed by the samples.
     */
    private static boolean skipV6SampleSeries(final ByteBuffer buf, final int sampleSize, final String name) {
        if (buf.remaining() < 4) {
            LOG.warn("Truncated sleep details version 6 {} samples", name);
            return false;
        }
        LOG.debug("{} samples from offset {}", name, Integer.toHexString(buf.position()));
        buf.getShort(); // time unit (i.e. sample rate)
        final int count = buf.getShort() & 0xffff;
        if (count == 0) {
            return true;
        }
        final long length = 4L + (long) count * sampleSize;
        if (buf.remaining() < length) {
            LOG.warn("Truncated sleep details version 6 {} samples: {} declared", name, count);
            return false;
        }
        buf.position(buf.position() + (int) length);
        return true;
    }

    /**
     * Whether stage samples are already stored for the given existing sleep session.
     */
    private static boolean hasStoredStages(final DaoSession session, final Device device, final XiaomiSleepTimeSample existing) {
        final long start = existing.getTimestamp();
        final long end = existing.getWakeupTime() != null ? Math.max(existing.getWakeupTime(), start + 1) : start + 1;
        return session.getXiaomiSleepStageSampleDao().queryBuilder()
                .where(
                        XiaomiSleepStageSampleDao.Properties.DeviceId.eq(device.getId()),
                        XiaomiSleepStageSampleDao.Properties.Timestamp.ge(start),
                        XiaomiSleepStageSampleDao.Properties.Timestamp.lt(end)
                )
                .count() > 0;
    }

    private static boolean readStagePacketHeader(final ByteBuffer buffer) {
        while (buffer.remaining() >= 17) {
            if (buffer.getInt() == 0xfffcfafb) {
                return true;
            }
            // rollback to second byte of header
            buffer.position(buffer.position() - 3);
        }
        return false;
    }

    private static int decodeStage(final int rawStage) {
        switch (rawStage) {
            case 0:
                return 5; // AWAKE
            case 1:
                return 3; // LIGHT_SLEEP
            case 2:
                return 2; // DEEP_SLEEP
            case 3:
                return 4; // REM_SLEEP
            case 4:
                return 0; // NOT_SLEEP
            default:
                return 1; // N/A
        }
    }
}
