package org.lucee.extension.debugger;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

public final class ProfileCollector {
	private static final int MAX_REQUESTS = 100;
	private static final int MAX_LINES_PER_REQUEST = 1000;
	private static final int MAX_QUERIES_PER_REQUEST = 50;
	private static final int MAX_SQL_CHARS = 4096;
	private static final AtomicLong nextRecordingId = new AtomicLong();

	private static volatile Capture activeCapture;
	private static volatile String unavailableReason = "Native profiling collector is not installed";
	private static volatile boolean available;

	private ProfileCollector() {
	}

	public static synchronized void setAvailable() {
		available = true;
		unavailableReason = null;
	}

	public static synchronized void setUnavailable(String reason) {
		clearActiveCapture();
		available = false;
		unavailableReason = reason == null || reason.trim().isEmpty()
			? "Native profiling collector is unavailable"
			: reason;
	}

	public static synchronized String startCapture() {
		if (!available) {
			throw new IllegalStateException(unavailableReason);
		}
		if (activeCapture != null) {
			throw new IllegalStateException("A profiling capture is already active");
		}
		Capture capture = new Capture(UUID.randomUUID().toString());
		activeCapture = capture;
		return capture.captureId;
	}

	public static synchronized ProfileSnapshot snapshot(String captureId) {
		Capture capture = requireCapture(captureId);
		return capture.snapshot();
	}

	public static synchronized void stopCapture(String captureId) {
		Capture capture = requireCapture(captureId);
		activeCapture = null;
		capture.clear();
	}

	public static synchronized void clearSession() {
		clearActiveCapture();
		available = false;
		unavailableReason = "Native profiling collector is not installed for the active DAP session";
	}

	static RequestRecording beginRequest(String requestId, long threadId) {
		Capture capture = activeCapture;
		return capture == null ? null : capture.beginRequest(requestId, threadId);
	}

	static void completeRequest(RequestRecording recording) {
		if (recording != null) {
			recording.capture.completeRequest(recording);
		}
	}

	static void failCapture(RequestRecording recording, String reason) {
		if (recording != null) {
			recording.capture.fail(reason);
		}
	}

	private static Capture requireCapture(String captureId) {
		Capture capture = activeCapture;
		if (capture == null) {
			throw new IllegalStateException("No profiling capture is active");
		}
		if (!capture.captureId.equals(captureId)) {
			throw new IllegalStateException("Invalid profiling capture ID");
		}
		return capture;
	}

	private static void clearActiveCapture() {
		Capture capture = activeCapture;
		activeCapture = null;
		if (capture != null) {
			capture.clear();
		}
	}

	public static final class ProfileSnapshot {
		public final String captureId;
		public final List<Map<String, Object>> requests;
		public final long evictedRequests;

		private ProfileSnapshot(String captureId, List<Map<String, Object>> requests, long evictedRequests) {
			this.captureId = captureId;
			this.requests = requests;
			this.evictedRequests = evictedRequests;
		}
	}

	static final class RequestRecording {
		private final Capture capture;
		private final long recordingId;
		private final String requestId;
		private final long threadId;
		private final Map<String, Deque<SpanStart>> openSpans = new HashMap<>();
		private final Map<LineKey, LineTiming> lineTimings = new LinkedHashMap<>();
		private final List<Map<String, Object>> queries = new ArrayList<>();
		private boolean linesTruncated;
		private boolean queriesTruncated;
		private boolean closed;

		private RequestRecording(Capture capture, long recordingId, String requestId, long threadId) {
			this.capture = capture;
			this.recordingId = recordingId;
			this.requestId = requestId;
			this.threadId = threadId;
		}

		synchronized void startSpan(String path, int line, String id, long startNanos) {
			if (closed) {
				return;
			}
			String key = id == null ? "" : id;
			openSpans.computeIfAbsent(key, ignored -> new ArrayDeque<>())
				.addLast(new SpanStart(path, line > 0 ? line : null, startNanos));
		}

		synchronized void endSpan(String path, int line, String id, long endNanos) {
			if (closed) {
				return;
			}
			String key = id == null ? "" : id;
			Deque<SpanStart> starts = openSpans.get(key);
			if (starts == null || starts.isEmpty()) {
				return;
			}
			SpanStart start = starts.removeLast();
			if (starts.isEmpty()) {
				openSpans.remove(key);
			}
			Integer endLine = line > 0 ? line : null;
			LineKey lineKey = new LineKey(start.path, start.line, endLine);
			LineTiming timing = lineTimings.get(lineKey);
			if (timing == null) {
				if (lineTimings.size() >= MAX_LINES_PER_REQUEST) {
					linesTruncated = true;
					return;
				}
				timing = new LineTiming(lineKey);
				lineTimings.put(lineKey, timing);
			}
			timing.count++;
			timing.durationNanos += Math.max(0L, endNanos - start.startNanos);
		}

		synchronized void addQuery(String sourcePath, Integer line, long durationNanos, String sql) {
			if (closed) {
				return;
			}
			if (queries.size() >= MAX_QUERIES_PER_REQUEST) {
				queriesTruncated = true;
				return;
			}
			String boundedSql = sql;
			if (boundedSql != null && boundedSql.length() > MAX_SQL_CHARS) {
				boundedSql = boundedSql.substring(0, MAX_SQL_CHARS);
				queriesTruncated = true;
			}
			Map<String, Object> source = new LinkedHashMap<>();
			source.put("path", sourcePath);
			Map<String, Object> query = new LinkedHashMap<>();
			query.put("source", Collections.unmodifiableMap(source));
			query.put("line", line);
			query.put("durationNanos", Math.max(0L, durationNanos));
			query.put("sql", boundedSql);
			queries.add(Collections.unmodifiableMap(query));
		}

		private synchronized Map<String, Object> toProfile() {
			List<Map<String, Object>> lines = new ArrayList<>(lineTimings.size());
			for (LineTiming timing : lineTimings.values()) {
				lines.add(timing.toMap());
			}
			Map<String, Object> profile = new LinkedHashMap<>();
			profile.put("requestId", requestId);
			profile.put("threadId", threadId);
			profile.put("lines", Collections.unmodifiableList(lines));
			profile.put("linesTruncated", linesTruncated);
			profile.put("queries", Collections.unmodifiableList(new ArrayList<>(queries)));
			profile.put("queriesTruncated", queriesTruncated);
			return Collections.unmodifiableMap(profile);
		}

		private synchronized void clear() {
			closed = true;
			openSpans.clear();
			lineTimings.clear();
			queries.clear();
		}
	}

	private static final class Capture {
		private final String captureId;
		private final Map<Long, RequestRecording> inFlight = new ConcurrentHashMap<>();
		private final Deque<Map<String, Object>> completed = new ArrayDeque<>();
		private long evictedRequests;
		private String failureReason;
		private boolean closed;

		private Capture(String captureId) {
			this.captureId = captureId;
		}

		private RequestRecording beginRequest(String requestId, long threadId) {
			synchronized (this) {
				if (closed) {
					return null;
				}
				long recordingId = nextRecordingId.incrementAndGet();
				RequestRecording recording = new RequestRecording(this, recordingId, requestId, threadId);
				inFlight.put(recordingId, recording);
				return recording;
			}
		}

		private void completeRequest(RequestRecording recording) {
			Map<String, Object> profile = recording.toProfile();
			synchronized (this) {
				inFlight.remove(recording.recordingId);
				if (closed) {
					recording.clear();
					return;
				}
				if (completed.size() == MAX_REQUESTS) {
					completed.removeFirst();
					evictedRequests++;
				}
				completed.addLast(profile);
				recording.clear();
			}
		}

		private synchronized ProfileSnapshot snapshot() {
			if (failureReason != null) {
				throw new IllegalStateException("Profiling capture failed: " + failureReason);
			}
			return new ProfileSnapshot(captureId, Collections.unmodifiableList(new ArrayList<>(completed)), evictedRequests);
		}

		private synchronized void fail(String reason) {
			if (closed) {
				return;
			}
			failureReason = reason == null || reason.trim().isEmpty() ? "Lucee query profiling data is unavailable" : reason;
			closed = true;
			completed.clear();
			evictedRequests = 0;
			for (RequestRecording recording : inFlight.values()) {
				recording.clear();
			}
			inFlight.clear();
		}

		private synchronized void clear() {
			closed = true;
			completed.clear();
			evictedRequests = 0;
			for (RequestRecording recording : inFlight.values()) {
				recording.clear();
			}
			inFlight.clear();
		}
	}

	private static final class SpanStart {
		private final String path;
		private final Integer line;
		private final long startNanos;

		private SpanStart(String path, Integer line, long startNanos) {
			this.path = path;
			this.line = line;
			this.startNanos = startNanos;
		}
	}

	private static final class LineKey {
		private final String path;
		private final Integer startLine;
		private final Integer endLine;

		private LineKey(String path, Integer startLine, Integer endLine) {
			this.path = path;
			this.startLine = startLine;
			this.endLine = endLine;
		}

		@Override
		public boolean equals(Object other) {
			if (this == other) {
				return true;
			}
			if (!(other instanceof LineKey)) {
				return false;
			}
			LineKey that = (LineKey) other;
			return Objects.equals(path, that.path)
				&& Objects.equals(startLine, that.startLine)
				&& Objects.equals(endLine, that.endLine);
		}

		@Override
		public int hashCode() {
			return Objects.hash(path, startLine, endLine);
		}
	}

	private static final class LineTiming {
		private final LineKey key;
		private int count;
		private long durationNanos;

		private LineTiming(LineKey key) {
			this.key = key;
		}

		private Map<String, Object> toMap() {
			Map<String, Object> source = new LinkedHashMap<>();
			source.put("path", key.path);
			Map<String, Object> line = new LinkedHashMap<>();
			line.put("source", Collections.unmodifiableMap(source));
			line.put("startLine", key.startLine);
			line.put("endLine", key.endLine);
			line.put("count", count);
			line.put("durationNanos", durationNanos);
			return Collections.unmodifiableMap(line);
		}
	}
}