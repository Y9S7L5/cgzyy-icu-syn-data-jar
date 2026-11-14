package com.digixmed.icu.viform.service;

import org.junit.jupiter.api.Test;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link IbpPositionSyncService#resolveEligibleCheckpoints} 单元测试。
 *
 * <p>覆盖：时点后延迟门槛、边界包含性、补偿回溯窗口、跨天窗口的检查点数量。</p>
 */
class IbpPositionSyncServiceTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final List<String> CHECKPOINT_TIMES =
            Arrays.asList("02:00", "06:00", "10:00", "14:00", "18:00", "22:00");
    private static final int DELAY_MINUTES = 5;
    private static final int LOOKBACK_HOURS = 24;

    private static ZonedDateTime zdt(int month, int day, int hour, int minute) {
        return ZonedDateTime.of(2026, month, day, hour, minute, 0, 0, ZONE);
    }

    /** 检查点 Date 的 yyyy-MM-ddTHH:mm 表示（便于按日期+时间精确断言） */
    private static List<String> toDateTimeStrings(List<Date> checkpoints) {
        return checkpoints.stream()
                .map(d -> d.toInstant().atZone(ZONE).toLocalDateTime().toString().substring(0, 16))
                .collect(Collectors.toList());
    }

    @Test
    void delayGate_excludesCheckpointBeforeDelayElapsed() {
        // 10:04：10:00 的检查点需 10:05 起才回传，此刻不应包含
        ZonedDateTime now = zdt(11, 8, 10, 4);
        List<Date> result = IbpPositionSyncService.resolveEligibleCheckpoints(
                now, CHECKPOINT_TIMES, DELAY_MINUTES, LOOKBACK_HOURS);

        List<String> times = toDateTimeStrings(result);
        assertFalse(times.contains("2026-11-08T10:00"), "10:04 时 10:00 检查点未到回传时刻，不应包含");
        assertTrue(times.contains("2026-11-08T06:00"), "今天的 06:00 早已过回传时刻，应包含");
    }

    @Test
    void delayGate_inclusiveBoundary_atExactlyDelayMinutes() {
        // 02:05:00 整：02:00 的检查点恰好到回传时刻（+5min ≤ now），应包含
        ZonedDateTime now = zdt(11, 8, 2, 5);
        List<Date> result = IbpPositionSyncService.resolveEligibleCheckpoints(
                now, CHECKPOINT_TIMES, DELAY_MINUTES, LOOKBACK_HOURS);

        List<String> times = toDateTimeStrings(result);
        assertTrue(times.contains("2026-11-08T02:00"), "02:05:00 时 02:00 检查点恰好到回传时刻，应包含（边界含）");
    }

    @Test
    void lookbackWindow_returnsExactlySixCheckpoints() {
        // 2026-11-08 10:06，回溯 24h → 窗口 [11-07 10:06, 11-08 10:06]
        // 昨天(11-07)：14:00 18:00 22:00（02/06/10:00 早于窗口起点）
        // 今天(11-08)：02:00 06:00 10:00（10:00+5min=10:05 ≤ 10:06，已到回传时刻）
        ZonedDateTime now = zdt(11, 8, 10, 6);
        List<Date> result = IbpPositionSyncService.resolveEligibleCheckpoints(
                now, CHECKPOINT_TIMES, DELAY_MINUTES, LOOKBACK_HOURS);

        assertEquals(6, result.size(),
                "24h 窗口内恰好 6 个检查点：昨天14/18/22 + 今天02/06/10");

        List<String> expected = Arrays.asList(
                "2026-11-07T14:00", "2026-11-07T18:00", "2026-11-07T22:00",
                "2026-11-08T02:00", "2026-11-08T06:00", "2026-11-08T10:00");
        assertEquals(expected, toDateTimeStrings(result), "检查点应按时间升序且精确匹配");
    }

    @Test
    void lookbackWindow_excludesCheckpointBeforeWindowStart() {
        // now=11-08 10:05，窗口起点 11-07 10:05 → 11-07 10:00 在窗口外（早于起点）
        ZonedDateTime now = zdt(11, 8, 10, 5);
        List<Date> result = IbpPositionSyncService.resolveEligibleCheckpoints(
                now, CHECKPOINT_TIMES, DELAY_MINUTES, LOOKBACK_HOURS);

        List<String> actual = toDateTimeStrings(result);
        // 11-07 10:00 早于窗口起点 10:05，被剔除
        assertFalse(actual.contains("2026-11-07T10:00"),
                "窗口起点之前的检查点不应包含");
        assertEquals(6, result.size());
    }

    @Test
    void todayOnly_beforeAnyCheckpointElapsed() {
        // 00:03：昨天窗口内的都合格，今天尚无检查点到回传时刻
        ZonedDateTime now = zdt(11, 8, 0, 3);
        List<Date> result = IbpPositionSyncService.resolveEligibleCheckpoints(
                now, CHECKPOINT_TIMES, DELAY_MINUTES, LOOKBACK_HOURS);

        List<String> times = toDateTimeStrings(result);
        assertFalse(times.contains("2026-11-08T02:00"), "今天的 02:00 远未到回传时刻，不应包含");
        // 窗口 [11-07 00:03, 11-08 00:03]：昨天 02:00 06:00 10:00 14:00 18:00 22:00 全部合格
        assertEquals(6, result.size());
    }
}
