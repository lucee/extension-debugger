package org.lucee.extension.debugger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ProfileCollectorTest {
	@AfterEach
	void tearDown() {
		ProfileCollector.clearSession();
	}

	@Test
	void capturesOnlyRequestsStartedDuringCaptureAndSnapshotsAreNonDestructive() {
		ProfileCollector.setAvailable();
		assertNull(ProfileCollector.beginRequest("before", 1));

		String captureId = ProfileCollector.startCapture();
		ProfileCollector.RequestRecording recording = ProfileCollector.beginRequest("during", 2);
		recording.startSpan("/during.cfm", 4, "statement", 10L);
		recording.endSpan("/during.cfm", 5, "statement", 30L);
		ProfileCollector.completeRequest(recording);

		ProfileCollector.ProfileSnapshot first = ProfileCollector.snapshot(captureId);
		ProfileCollector.ProfileSnapshot second = ProfileCollector.snapshot(captureId);
		assertEquals(1, first.requests.size());
		assertEquals(1, second.requests.size());
		assertEquals("during", first.requests.get(0).get("requestId"));
		assertEquals(20L, ((Map<?, ?>) ((List<?>) first.requests.get(0).get("lines")).get(0)).get("durationNanos"));
	}

	@Test
	void boundsCompletedRequestsAndCountsEvictions() {
		ProfileCollector.setAvailable();
		String captureId = ProfileCollector.startCapture();
		for (int i = 0; i < 101; i++) {
			ProfileCollector.RequestRecording recording = ProfileCollector.beginRequest("request-" + i, i);
			ProfileCollector.completeRequest(recording);
		}

		ProfileCollector.ProfileSnapshot snapshot = ProfileCollector.snapshot(captureId);
		assertEquals(100, snapshot.requests.size());
		assertEquals(1L, snapshot.evictedRequests);
		assertEquals("request-1", snapshot.requests.get(0).get("requestId"));
	}

	@Test
	void capturesQueriesAsBoundedPlainValues() {
		ProfileCollector.setAvailable();
		String captureId = ProfileCollector.startCapture();
		ProfileCollector.RequestRecording recording = ProfileCollector.beginRequest("query-request", 2);
		String oversizedSql = "x".repeat(4097);
		recording.addQuery("/query.cfm", 7, 42L, oversizedSql);
		for (int i = 0; i < 50; i++) {
			recording.addQuery("/query.cfm", 8, 1L, "SELECT " + i);
		}
		ProfileCollector.completeRequest(recording);

		Map<?, ?> profile = ProfileCollector.snapshot(captureId).requests.get(0);
		List<?> queries = (List<?>) profile.get("queries");
		Map<?, ?> query = (Map<?, ?>) queries.get(0);
		assertEquals(50, queries.size());
		assertEquals("/query.cfm", ((Map<?, ?>) query.get("source")).get("path"));
		assertEquals(7, query.get("line"));
		assertEquals(42L, query.get("durationNanos"));
		assertEquals(4096, ((String) query.get("sql")).length());
		assertEquals(true, profile.get("queriesTruncated"));
	}

	@Test
	void boundsLineRecordsPerRequest() {
		ProfileCollector.setAvailable();
		String captureId = ProfileCollector.startCapture();
		ProfileCollector.RequestRecording recording = ProfileCollector.beginRequest("line-request", 2);
		for (int line = 1; line <= 1001; line++) {
			String id = "line-" + line;
			recording.startSpan("/lines.cfm", line, id, line);
			recording.endSpan("/lines.cfm", line, id, line + 1L);
		}
		ProfileCollector.completeRequest(recording);

		Map<?, ?> profile = ProfileCollector.snapshot(captureId).requests.get(0);
		assertEquals(1000, ((List<?>) profile.get("lines")).size());
		assertEquals(true, profile.get("linesTruncated"));
	}

	@Test
	void queryCollectionFailureDiscardsCaptureData() {
		ProfileCollector.setAvailable();
		String captureId = ProfileCollector.startCapture();
		ProfileCollector.RequestRecording recording = ProfileCollector.beginRequest("query-request", 2);
		ProfileCollector.completeRequest(recording);

		ProfileCollector.failCapture(recording, "query data unavailable");
		assertThrows(IllegalStateException.class, () -> ProfileCollector.snapshot(captureId));
		ProfileCollector.stopCapture(captureId);
	}

	@Test
	void stopClearsInFlightAndCompletedProfileData() {
		ProfileCollector.setAvailable();
		String captureId = ProfileCollector.startCapture();
		ProfileCollector.RequestRecording recording = ProfileCollector.beginRequest("in-flight", 2);
		recording.addQuery("/query.cfm", 7, 42L, "SELECT secret");
		ProfileCollector.stopCapture(captureId);
		ProfileCollector.completeRequest(recording);

		String nextCaptureId = ProfileCollector.startCapture();
		assertEquals(0, ProfileCollector.snapshot(nextCaptureId).requests.size());
		ProfileCollector.stopCapture(nextCaptureId);
	}

	@Test
	void rejectsRepeatedStartAndInvalidCaptureIds() {
		ProfileCollector.setAvailable();
		String captureId = ProfileCollector.startCapture();
		assertThrows(IllegalStateException.class, ProfileCollector::startCapture);
		assertThrows(IllegalStateException.class, () -> ProfileCollector.snapshot("invalid"));
		ProfileCollector.stopCapture(captureId);
		assertThrows(IllegalStateException.class, () -> ProfileCollector.snapshot(captureId));
	}
}