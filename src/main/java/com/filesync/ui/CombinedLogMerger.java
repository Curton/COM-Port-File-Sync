package com.filesync.ui;

import com.filesync.sync.TimeSyncMarker;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Merges the local and remote log texts into one chronologically ordered view for the "save
 * combined log" feature. Lines are tagged with [LOCAL]/[REMOTE]. When both sides logged a TIME-SYNC
 * marker (written when a sync starts), the remote timestamps are shifted by the measured clock
 * offset so the two machines' logs interleave correctly despite clock differences; without markers
 * the merge falls back to time-of-day ordering, still unwrapping entries that cross midnight.
 */
public final class CombinedLogMerger {
    public static final String LOCAL_TAG = "[LOCAL] ";
    public static final String REMOTE_TAG = "[REMOTE] ";

    private static final int SOURCE_LOCAL = 0;
    private static final int SOURCE_REMOTE = 1;

    private static final int DAY_SECONDS = 24 * 60 * 60;

    /**
     * A backward jump at least this large is treated as crossing midnight rather than as a couple
     * of entries logged out of order; logs have second resolution and entries are appended in
     * order, so a real midnight wrap drops the time-of-day by nearly a full day.
     */
    private static final int MIDNIGHT_ROLLOVER_SECONDS = DAY_SECONDS / 2;

    private static final Pattern TIMESTAMP_PREFIX =
            Pattern.compile("^\\[(\\d{2}):(\\d{2}):(\\d{2})\\]\\s?(.*)$");

    private CombinedLogMerger() {}

    /**
     * Merges the two log texts, tagged and ordered chronologically. A line that does not start with
     * the "[HH:mm:ss] " prefix is treated as a continuation of the previous line.
     *
     * @return the merged text with a trailing newline
     */
    public static String merge(String localText, String remoteText) {
        ParsedLog local = parseLog(localText, SOURCE_LOCAL);
        ParsedLog remote = parseLog(remoteText, SOURCE_REMOTE);

        List<Entry> all = new ArrayList<>(local.entries.size() + remote.entries.size());
        all.addAll(local.entries);
        all.addAll(remote.entries);

        if (local.marker != null && remote.marker != null) {
            // The local marker epoch anchors the merged timeline; each entry's offset from its own
            // side's marker is measured on that side's unwrapped timeline (day rollovers
            // included), which is skew-free. Using the remote marker epoch directly would shift
            // remote entries by the full clock offset.
            long anchorEpochMs = local.marker.epochMs;
            for (Entry entry : all) {
                MarkerInfo anchor = entry.source == SOURCE_LOCAL ? local.marker : remote.marker;
                entry.sortKeyMs =
                        anchorEpochMs + (entry.unwrappedSeconds - anchor.unwrappedSeconds) * 1000L;
            }
        } else {
            // Without markers both logs start at their own first entry's day; shift the remote
            // timeline by whole days so its range lines up with the local one (e.g. when one side
            // only has entries from after midnight and the other still has pre-midnight ones).
            long remoteDayShiftSeconds = alignmentShiftSeconds(local.entries, remote.entries);
            for (Entry entry : all) {
                long timelineSeconds = entry.unwrappedSeconds;
                if (entry.source == SOURCE_REMOTE) {
                    timelineSeconds += remoteDayShiftSeconds;
                }
                entry.sortKeyMs = timelineSeconds * 1000L;
            }
        }

        all.sort(
                Comparator.comparingLong((Entry entry) -> entry.sortKeyMs)
                        .thenComparingInt(entry -> entry.source));

        StringBuilder merged = new StringBuilder();
        for (Entry entry : all) {
            merged.append(entry.source == SOURCE_LOCAL ? LOCAL_TAG : REMOTE_TAG)
                    .append(entry.line)
                    .append('\n');
        }
        return merged.toString();
    }

    /**
     * Clock offset between the two machines (local minus remote) in milliseconds, derived from the
     * last TIME-SYNC marker of each log. Returns null when either side has no marker.
     */
    public static Long computeClockOffsetMs(String localText, String remoteText) {
        MarkerInfo localMarker = parseLog(localText, SOURCE_LOCAL).marker;
        MarkerInfo remoteMarker = parseLog(remoteText, SOURCE_REMOTE).marker;
        if (localMarker == null || remoteMarker == null) {
            return null;
        }
        return localMarker.epochMs - remoteMarker.epochMs;
    }

    /**
     * Builds the timestamped file name for a combined log, e.g. combined_log_20260806_153000.txt.
     */
    public static String buildFileName(Date now) {
        return "combined_log_" + new SimpleDateFormat("yyyyMMdd_HHmmss").format(now) + ".txt";
    }

    /**
     * Whole-day shift (in seconds) to add to the remote timeline so its time range best aligns with
     * the local one. Both logs only carry time-of-day values, so aligning their midpoints picks the
     * day offset that makes the two logs overlap instead of landing a remote log that starts after
     * midnight before the local log's previous-day entries.
     */
    private static long alignmentShiftSeconds(List<Entry> localEntries, List<Entry> remoteEntries) {
        if (localEntries.isEmpty() || remoteEntries.isEmpty()) {
            return 0;
        }
        long localMidpoint = midpointSeconds(localEntries);
        long remoteMidpoint = midpointSeconds(remoteEntries);
        long difference = localMidpoint - remoteMidpoint;
        return Math.round((double) difference / DAY_SECONDS) * DAY_SECONDS;
    }

    private static long midpointSeconds(List<Entry> entries) {
        long min = Long.MAX_VALUE;
        long max = Long.MIN_VALUE;
        for (Entry entry : entries) {
            min = Math.min(min, entry.unwrappedSeconds);
            max = Math.max(max, entry.unwrappedSeconds);
        }
        return (min + max) / 2;
    }

    private static ParsedLog parseLog(String text, int source) {
        List<Entry> entries = new ArrayList<>();
        MarkerInfo lastMarker = null;
        if (text != null && !text.isEmpty()) {
            int dayOffsetSeconds = 0;
            int previousSecondsOfDay = -1;
            for (String line : text.split("\r?\n", -1)) {
                if (line.isEmpty()) {
                    continue;
                }
                Matcher matcher = TIMESTAMP_PREFIX.matcher(line);
                if (matcher.matches()) {
                    int secondsOfDay = secondsOfDay(matcher);
                    if (previousSecondsOfDay >= 0
                            && previousSecondsOfDay - secondsOfDay >= MIDNIGHT_ROLLOVER_SECONDS) {
                        dayOffsetSeconds += DAY_SECONDS;
                    }
                    long unwrappedSeconds = (long) dayOffsetSeconds + secondsOfDay;
                    entries.add(new Entry(source, line, unwrappedSeconds));
                    previousSecondsOfDay = secondsOfDay;
                    Long epochMs = TimeSyncMarker.parseEpochMs(matcher.group(4));
                    if (epochMs != null) {
                        lastMarker = new MarkerInfo(epochMs, unwrappedSeconds);
                    }
                } else if (!entries.isEmpty()) {
                    Entry last = entries.get(entries.size() - 1);
                    last.line = last.line + "\n" + line;
                } else {
                    entries.add(new Entry(source, line, 0));
                }
            }
        }
        return new ParsedLog(entries, lastMarker);
    }

    /** Parses the matcher's HH:mm:ss capture groups into seconds since midnight. */
    private static int secondsOfDay(Matcher matcher) {
        return Integer.parseInt(matcher.group(1)) * 3600
                + Integer.parseInt(matcher.group(2)) * 60
                + Integer.parseInt(matcher.group(3));
    }

    private record ParsedLog(List<Entry> entries, MarkerInfo marker) {}

    private static final class Entry {
        final int source;
        String line;
        final long unwrappedSeconds;
        long sortKeyMs;

        Entry(int source, String line, long unwrappedSeconds) {
            this.source = source;
            this.line = line;
            this.unwrappedSeconds = unwrappedSeconds;
        }
    }

    private static final class MarkerInfo {
        final long epochMs;
        final long unwrappedSeconds;

        MarkerInfo(long epochMs, long unwrappedSeconds) {
            this.epochMs = epochMs;
            this.unwrappedSeconds = unwrappedSeconds;
        }
    }
}
