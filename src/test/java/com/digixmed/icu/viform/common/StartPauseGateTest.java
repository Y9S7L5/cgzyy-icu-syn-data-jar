package com.digixmed.icu.viform.common;

import com.digixmed.icu.viform.entity.Bedside;
import org.junit.jupiter.api.Test;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link StartPauseGate} 单元测试：param_压力调整「开始~暂停」窗口判断。
 */
class StartPauseGateTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private static Date d(int month, int day, int hour, int minute) {
        return Date.from(ZonedDateTime.of(2026, month, day, hour, minute, 0, 0, ZONE).toInstant());
    }

    private static Bedside marker(String strVal, Date time, boolean valid) {
        return marker(strVal, time, valid, null);
    }

    private static Bedside marker(String strVal, Date time, boolean valid, Date editTime) {
        Bedside b = new Bedside();
        b.setStrVal(strVal);
        b.setTime(time);
        b.setValid(valid);
        b.setEditTime(editTime);
        return b;
    }

    @Test
    void noRecords_isOut() {
        assertFalse(StartPauseGate.isInWindow(null, d(11, 9, 9, 0)), "无记录 → 窗口外");
        assertFalse(StartPauseGate.isInWindow(Collections.emptyList(), d(11, 9, 9, 0)));
        assertFalse(StartPauseGate.isInWindow(
                Collections.singletonList(marker("调整", d(11, 8, 10, 0), true)),
                d(11, 9, 9, 0)), "非 开始/暂停 的值不作为标记");
    }

    @Test
    void onlyPause_isOut() {
        List<Bedside> records = Collections.singletonList(
                marker(StartPauseGate.VALUE_PAUSE, d(11, 9, 10, 0), true));
        assertFalse(StartPauseGate.isInWindow(records, d(11, 10, 9, 0)), "只有暂停 → 窗口外");
    }

    @Test
    void onlyStart_windowOpens() {
        List<Bedside> records = Collections.singletonList(
                marker(StartPauseGate.VALUE_START, d(11, 8, 17, 41), true));
        assertTrue(StartPauseGate.isInWindow(records, d(11, 9, 9, 0)), "开始之后 → 窗口内");
        assertFalse(StartPauseGate.isInWindow(records, d(11, 8, 17, 40)), "开始之前 → 窗口外");
        assertTrue(StartPauseGate.isInWindow(records, d(11, 8, 17, 41)), "T 恰等于开始时点 → 窗口内（含）");
    }

    @Test
    void startThenPause_boundaries() {
        // 用户实例：开始 11-08 17:41 → 暂停 11-11 15:50（一组）
        List<Bedside> records = Arrays.asList(
                marker(StartPauseGate.VALUE_PAUSE, d(11, 11, 15, 50), true),
                marker(StartPauseGate.VALUE_START, d(11, 8, 17, 41), true));

        assertTrue(StartPauseGate.isInWindow(records, d(11, 9, 9, 0)), "窗口中间 → 内");
        assertTrue(StartPauseGate.isInWindow(records, d(11, 11, 14, 0)), "暂停当天、暂停前 → 内");
        assertFalse(StartPauseGate.isInWindow(records, d(11, 11, 15, 50)), "T 恰等于暂停时点 → 外（含暂停）");
        assertFalse(StartPauseGate.isInWindow(records, d(11, 11, 18, 0)), "暂停之后 → 外");
        assertFalse(StartPauseGate.isInWindow(records, d(11, 8, 17, 40)), "开始之前 → 外");
    }

    @Test
    void multipleGroups_secondStartReopens() {
        // 两组：开始₁→暂停₁，间歇，开始₂→（暂无暂停）
        List<Bedside> records = Arrays.asList(
                marker(StartPauseGate.VALUE_START, d(11, 8, 17, 41), true),
                marker(StartPauseGate.VALUE_PAUSE, d(11, 11, 15, 50), true),
                marker(StartPauseGate.VALUE_START, d(11, 12, 9, 0), true));

        assertFalse(StartPauseGate.isInWindow(records, d(11, 8, 12, 0)), "第一组开始前 → 外");
        assertTrue(StartPauseGate.isInWindow(records, d(11, 10, 9, 0)), "第一组窗口内 → 内");
        assertFalse(StartPauseGate.isInWindow(records, d(11, 11, 18, 0)), "两组之间的间歇 → 外");
        assertFalse(StartPauseGate.isInWindow(records, d(11, 12, 8, 0)), "第二组开始前 → 外");
        assertTrue(StartPauseGate.isInWindow(records, d(11, 13, 9, 0)), "第二次开始后 → 内（重新同步）");
    }

    @Test
    void invalidMarkerIgnored() {
        List<Bedside> records = Arrays.asList(
                marker(StartPauseGate.VALUE_START, d(11, 8, 17, 41), false), // 作废的开始
                marker(StartPauseGate.VALUE_PAUSE, d(11, 9, 10, 0), true));

        assertFalse(StartPauseGate.isInWindow(records, d(11, 10, 9, 0)),
                "作废标记不生效，只认有效记录 → 最近标记是暂停 → 外");
        assertFalse(StartPauseGate.isInWindow(records, d(11, 8, 18, 0)),
                "作废的开始不生效 → 无有效标记 → 外");
    }

    @Test
    void sameTimeMarkers_latestEditTimeWins() {
        // 同一 time 补录修正：后录入的暂停覆盖先前的开始
        List<Bedside> records = Arrays.asList(
                marker(StartPauseGate.VALUE_START, d(11, 8, 17, 41), true, d(11, 8, 18, 0)),
                marker(StartPauseGate.VALUE_PAUSE, d(11, 8, 17, 41), true, d(11, 8, 19, 0)));

        assertFalse(StartPauseGate.isInWindow(records, d(11, 9, 9, 0)),
                "同一时点取 editTime 最新（暂停）→ 外");
    }
}
