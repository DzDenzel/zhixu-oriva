package com.planlock.record.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.planlock.record.dto.RhythmSummary;
import com.planlock.record.dto.RhythmInputs;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.*;

class RhythmStatsTest {
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();

    @Test void sharedGoldenFixtureMatchesEveryField() throws Exception {
        var fixture = readFixture("rhythm-golden.json");
        for (var test : fixture.path("cases")) {
            var plans = json.readerForListOf(RhythmInputs.Plan.class).<List<RhythmInputs.Plan>>readValue(test.path("plans"));
            var executions = json.readerForListOf(RhythmInputs.Execution.class).<List<RhythmInputs.Execution>>readValue(test.path("executions"));
            var behavior = json.readerForListOf(RhythmInputs.Behavior.class).<List<RhythmInputs.Behavior>>readValue(test.path("behavior"));
            var actual = RhythmStats.aggregate(plans, executions, behavior, LocalDate.of(2026, 10, 4), 62, "Synced", json);
            var actualTree = json.readTree(json.writeValueAsString(actual));
            var expectedTree = test.path("expected");
            assertMatchesGoldenBaseline(actualTree, expectedTree, test.path("name").asText());
            if ("cross-month-disabled-status3-replay-multi-device".equals(test.path("name").asText())) {
                assertThat(actual.distraction().seconds7d()).isEqualTo(840);
                assertThat(actual.distraction().eventCount7d()).isEqualTo(4);
                assertThat(actual.distraction().topSources())
                        .containsExactly(
                                new RhythmSummary.DistractionSource("A", 5, 300, 1),
                                new RhythmSummary.DistractionSource("B", 4, 240, 1),
                                new RhythmSummary.DistractionSource("C", 3, 180, 1)
                        );
                assertThat(actual.distraction().recentEvents())
                        .extracting(RhythmSummary.DistractionEvent::appName)
                        .containsExactly("D", "C", "B", "A");
            }
        }
    }

    private void assertMatchesGoldenBaseline(JsonNode actual, JsonNode expected, String caseName) {
        if (expected.isObject()) {
            assertThat(actual.isObject()).as(caseName).isTrue();
            var fields = expected.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                String key = entry.getKey();
                assertThat(actual.has(key)).as("%s missing field %s", caseName, key).isTrue();
                assertMatchesGoldenBaseline(actual.get(key), entry.getValue(), caseName + "." + key);
            }
            if (!caseName.endsWith(".distraction") && !caseName.contains(".distraction.topSources[")) {
                assertThat(actual.size()).as("%s unexpected extra fields", caseName).isEqualTo(expected.size());
            }
            return;
        }
        if (expected.isArray()) {
            assertThat(actual.isArray()).as(caseName).isTrue();
            assertThat(actual.size()).as(caseName).isEqualTo(expected.size());
            for (int i = 0; i < expected.size(); i++) {
                assertMatchesGoldenBaseline(actual.get(i), expected.get(i), caseName + "[" + i + "]");
            }
            return;
        }
        assertThat(actual).as(caseName).isEqualTo(expected);
    }

    @Test void missingFixtureReportsItsTestResourcePath() {
        assertThatThrownBy(() -> readFixture("missing-rhythm-golden.json"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("backend/planlock-record/src/test/resources/missing-rhythm-golden.json");
    }

    private JsonNode readFixture(String name) throws IOException {
        try (var stream = RhythmStatsTest.class.getResourceAsStream("/" + name)) {
            if (stream == null) {
                throw new IllegalStateException("Missing test fixture: backend/planlock-record/src/test/resources/"
                        + name + "; ensure the complete source and test resources are available.");
            }
            return json.readTree(stream);
        }
    }

    @Test void invalidCalendarWindowIsRejected() {
        assertThatIllegalArgumentException().isThrownBy(() -> RhythmStats.aggregate(List.of(), List.of(), List.of(),
                LocalDate.of(2026, 10, 4), 0, "Synced", json));
    }

    @Test void ownAppIsExcludedAndExpandedCalendarDoesNotChangeSummaryWindows() {
        var today = LocalDate.of(2026, 10, 4);
        var own = new RhythmInputs.Behavior(1L, "host", "知序", "com.planlock.app", today.atTime(9, 0), today.atTime(10, 0), 3_600_000L);
        var qaVariant = new RhythmInputs.Behavior(2L, "qa1", "知序", " com.planlock.app.qa ", today.atTime(10, 0), today.atTime(10, 4), 240_000L);
        var req044Qa = new RhythmInputs.Behavior(3L, "qa2", "知序", "COM.PLANLOCK.REQ044.QA", today.atTime(11, 0), today.atTime(11, 2), 120_000L);
        var shortWindow = RhythmStats.aggregate(List.of(), List.of(), List.of(own, qaVariant, req044Qa), today, 30, "Synced", json);
        var expanded = RhythmStats.aggregate(List.of(), List.of(), List.of(own, qaVariant, req044Qa), today, 62, "Synced", json);
        assertThat(expanded.distraction()).isNull();
        assertThat(expanded.days()).hasSize(62);
        assertThat(expanded.days().subList(32, 62)).isEqualTo(shortWindow.days());
        assertThat(expanded.focusMinutes30d()).isEqualTo(shortWindow.focusMinutes30d());
        assertThat(expanded.completionRate7d()).isEqualTo(shortWindow.completionRate7d());
    }

    @Test void distractionComputesSubMinuteSecondsCountsAndCapsRecentEventsAtTwenty() {
        var today = LocalDate.of(2026, 10, 4);
        var plan = new RhythmInputs.Plan(10L, "高数复习", "学习", "{\"type\":\"daily\"}", 1, null);
        List<RhythmInputs.Behavior> rows = new java.util.ArrayList<>();
        // 21 条外部应用切出：含 500ms（按 1s 计）与 38500ms（按 38s 计），并混入 1 条 QA 包名
        rows.add(new RhythmInputs.Behavior(100L, "qa-skip", "知序", "com.planlock.app.qa",
                today.atTime(8, 0), today.atTime(8, 4), 240_000L, 10L, "高数复习", "ACCESSIBILITY"));
        for (int i = 1; i <= 20; i++) {
            long ms = i == 20 ? 500L : 1_500L;
            rows.add(new RhythmInputs.Behavior((long) i, "c-" + i, "微信", "com.tencent.mm",
                    today.atTime(9, i), today.atTime(9, i, 1), ms, 10L, null, "ACCESSIBILITY"));
        }
        rows.add(new RhythmInputs.Behavior(21L, "c-21", "微博", "com.sina.weibo",
                today.atTime(10, 0), today.atTime(10, 0, 38), 38_500L, 10L, "高数复习", "USAGE_STATS_APPROXIMATE"));

        var summary = RhythmStats.aggregate(List.of(plan), List.of(), rows, today, 30, "Synced", json);
        var d = summary.distraction();

        assertThat(d).isNotNull();
        assertThat(d.minutes7d()).isEqualTo(1); // 19 * 1500 + 500 + 38500 = 67500ms -> 1 min
        assertThat(d.seconds7d()).isEqualTo(67);
        assertThat(d.eventCount7d()).isEqualTo(21);
        assertThat(d.topSources()).containsExactly(
                new RhythmSummary.DistractionSource("微博", 0, 38, 1),
                new RhythmSummary.DistractionSource("微信", 0, 29, 20)
        );
        assertThat(d.recentEvents()).hasSize(20);
        var newest = d.recentEvents().getFirst();
        assertThat(newest.appName()).isEqualTo("微博");
        assertThat(newest.packageName()).isEqualTo("com.sina.weibo");
        assertThat(newest.planId()).isEqualTo(10L);
        assertThat(newest.planName()).isEqualTo("高数复习");
        assertThat(newest.startedAt()).isEqualTo("2026-10-04T10:00:00");
        assertThat(newest.endedAt()).isEqualTo("2026-10-04T10:00:38");
        assertThat(newest.durationSec()).isEqualTo(38);
        assertThat(newest.sourceLevel()).isEqualTo("USAGE_STATS_APPROXIMATE");

        var subSecond = d.recentEvents().get(1);
        assertThat(subSecond.appName()).isEqualTo("微信");
        assertThat(subSecond.planName()).isEqualTo("高数复习");
        assertThat(subSecond.durationSec()).isEqualTo(1);
    }

    @Test void recentEventsTieBreaksSameStartedAtByIdDescendingIgnoringEndedAt() {
        var today = LocalDate.of(2026, 10, 4);
        var plan = new RhythmInputs.Plan(10L, "专注", "学习", "{\"type\":\"daily\"}", 1, null);
        var lowerIdLongerEnd = new RhythmInputs.Behavior(5L, "c-5", "应用A", "app.a",
                today.atTime(10, 0, 0), today.atTime(10, 5, 0), 300_000L, 10L, "专注", "ACCESSIBILITY");
        var higherIdShorterEnd = new RhythmInputs.Behavior(9L, "c-9", "应用B", "app.b",
                today.atTime(10, 0, 0), today.atTime(10, 0, 10), 10_000L, 10L, "专注", "ACCESSIBILITY");

        var summary = RhythmStats.aggregate(List.of(plan), List.of(), List.of(lowerIdLongerEnd, higherIdShorterEnd),
                today, 30, "Synced", json);

        assertThat(summary.distraction().recentEvents())
                .extracting(RhythmSummary.DistractionEvent::appName)
                .containsExactly("应用B", "应用A");
    }

    @Test void legacyTwoArgDistractionConstructorsPreserveBackwardCompatibility() {
        var source = new RhythmSummary.DistractionSource("微信", 3);
        var distraction = new RhythmSummary.Distraction(3, List.of(source));
        assertThat(source.seconds()).isZero();
        assertThat(source.count()).isZero();
        assertThat(distraction.seconds7d()).isZero();
        assertThat(distraction.eventCount7d()).isZero();
        assertThat(distraction.recentEvents()).isEmpty();
    }
}
