package com.digixmed.icu.viform.service;

import com.digixmed.icu.viform.entity.Bedside;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link PatientExitStatusService} 退出截止时间判定单元测试。
 *
 * <p>覆盖：退出类状态命中、非退出状态不命中、最新记录优先、
 * valid=false 作废不参与、空白 strVal 不参与、无 time 不参与、isAfterExit 边界。</p>
 */
class PatientExitStatusServiceTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private static Date date(int month, int day, int hour, int minute) {
        return Date.from(LocalDateTime.of(2026, month, day, hour, minute, 0)
                .atZone(ZONE).toInstant());
    }

    private static Bedside status(String strVal, Date time, Boolean valid) {
        Bedside b = new Bedside();
        b.setPid("p1");
        b.setCode(PatientExitStatusService.CODE_PATIENT_STATUS);
        b.setStrVal(strVal);
        b.setTime(time);
        b.setValid(valid);
        return b;
    }

    // ── computeExitCutoff ──────────────────────────────────────────

    @Test
    void exitStatus_returnsRecordTime() {
        Date cutoff = PatientExitStatusService.computeExitCutoff(
                Collections.singletonList(status("出院", date(12, 1, 10, 0), true)));
        assertEquals(date(12, 1, 10, 0), cutoff, "出院应返回该记录 time 作为截止时间");
    }

    @Test
    void transferOutAndDeath_alsoReturnCutoff() {
        assertNotNull(PatientExitStatusService.computeExitCutoff(
                Collections.singletonList(status("转出", date(12, 1, 10, 0), true))));
        assertNotNull(PatientExitStatusService.computeExitCutoff(
                Collections.singletonList(status("死亡", date(12, 1, 10, 0), true))));
    }

    @Test
    void admitOrTransferIn_returnsNull() {
        assertNull(PatientExitStatusService.computeExitCutoff(
                Collections.singletonList(status("入院", date(12, 1, 10, 0), true))));
        assertNull(PatientExitStatusService.computeExitCutoff(
                Collections.singletonList(status("转入", date(12, 1, 10, 0), true))));
        assertNull(PatientExitStatusService.computeExitCutoff(
                Collections.singletonList(status("手术", date(12, 1, 10, 0), true))));
    }

    @Test
    void latestStatusWins_transferInAfterExit_clearsCutoff() {
        // 出院(12-01 10:00) 之后又 转入(12-03 08:00) → 最新是转入，截止解除
        Date cutoff = PatientExitStatusService.computeExitCutoff(Arrays.asList(
                status("出院", date(12, 1, 10, 0), true),
                status("转入", date(12, 3, 8, 0), true)));
        assertNull(cutoff, "最新状态为转入时应解除截止");
    }

    @Test
    void latestStatusWins_exitIsLatest() {
        // 转入(12-01) → 转出(12-05)：最新是转出 → 有截止
        Date cutoff = PatientExitStatusService.computeExitCutoff(Arrays.asList(
                status("转入", date(12, 1, 8, 0), true),
                status("转出", date(12, 5, 16, 0), true)));
        assertEquals(date(12, 5, 16, 0), cutoff);
    }

    @Test
    void invalidRecord_ignored() {
        // 作废的出院记录不参与判定，剩余最新为入院 → 无截止
        Date cutoff = PatientExitStatusService.computeExitCutoff(Arrays.asList(
                status("入院", date(12, 1, 8, 0), true),
                status("出院", date(12, 2, 10, 0), false)));
        assertNull(cutoff, "valid=false 的出院记录应被忽略");
    }

    @Test
    void blankStrVal_ignored() {
        // 空白状态不参与判定，剩余最新为出院 → 有截止
        Date cutoff = PatientExitStatusService.computeExitCutoff(Arrays.asList(
                status("出院", date(12, 2, 10, 0), true),
                status("  ", date(12, 3, 9, 0), true),
                status(null, date(12, 4, 9, 0), true)));
        assertEquals(date(12, 2, 10, 0), cutoff, "空白 strVal 不应覆盖真实状态");
    }

    @Test
    void nullTime_ignored() {
        Date cutoff = PatientExitStatusService.computeExitCutoff(Arrays.asList(
                status("死亡", null, true),
                status("入院", date(12, 1, 8, 0), true)));
        assertNull(cutoff, "无 time 的记录不参与判定");
    }

    @Test
    void emptyOrNullList_returnsNull() {
        assertNull(PatientExitStatusService.computeExitCutoff(null));
        assertNull(PatientExitStatusService.computeExitCutoff(Collections.emptyList()));
    }

    // ── isAfterExit ────────────────────────────────────────────────

    @Test
    void isAfterExit_strictlyAfter() {
        Date cutoff = date(12, 1, 10, 0);
        // 晚于截止 → true（不同步）
        assertTrue(PatientExitStatusService.isAfterExit(date(12, 1, 10, 1), cutoff));
        // 等于截止 → false（截止点本身仍同步）
        assertFalse(PatientExitStatusService.isAfterExit(date(12, 1, 10, 0), cutoff));
        // 早于截止 → false
        assertFalse(PatientExitStatusService.isAfterExit(date(12, 1, 9, 59), cutoff));
    }

    @Test
    void isAfterExit_nullCutoffOrTime() {
        Date someTime = date(12, 1, 10, 0);
        assertFalse(PatientExitStatusService.isAfterExit(someTime, null), "无截止时间不限制");
        assertFalse(PatientExitStatusService.isAfterExit(null, someTime), "记录无 time 不跳过");
    }

    // ── 集成场景 ──────────────────────────────────────────────────

    @Test
    void scenario_exitAtNoon_recordsBeforeSyncedAfterSkipped() {
        // 场景：患者 12-01 12:00 出院
        Date cutoff = PatientExitStatusService.computeExitCutoff(
                Collections.singletonList(status("出院", date(12, 1, 12, 0), true)));

        List<Date> synced = Arrays.asList(
                date(12, 1, 8, 0),    // 出院前 → 同步
                date(12, 1, 12, 0),   // 出院时刻 → 同步（边界含）
                date(12, 1, 12, 1),   // 出院后 → 不同步
                date(12, 2, 9, 0));   // 次日 → 不同步

        assertFalse(PatientExitStatusService.isAfterExit(synced.get(0), cutoff));
        assertFalse(PatientExitStatusService.isAfterExit(synced.get(1), cutoff));
        assertTrue(PatientExitStatusService.isAfterExit(synced.get(2), cutoff));
        assertTrue(PatientExitStatusService.isAfterExit(synced.get(3), cutoff));
    }
}
