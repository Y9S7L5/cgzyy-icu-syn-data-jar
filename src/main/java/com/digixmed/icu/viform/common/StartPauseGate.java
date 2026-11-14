package com.digixmed.icu.viform.common;

import com.digixmed.icu.viform.entity.Bedside;

import java.util.Comparator;
import java.util.Date;
import java.util.List;

/**
 * param_压力调整「开始~暂停」窗口门槛。
 *
 * <p>把 param_压力调整 的「开始」「暂停」记录看作状态标记：从一条「开始」到下一条
 * 「暂停」为一个有效窗口（组），目标时点 T 落在窗口内才允许同步——
 * 即「最近一条 time ≤ T 的有效标记是开始」。暂停之后、尚无开始记录、
 * 多个窗口之间的间歇期都视为窗口外，不同步。</p>
 *
 * <p>支持多次「开始」（多组）：如 开始₁→暂停₁→开始₂→暂停₂，T 在开始₂ 之后
 * 即进入第二个窗口重新同步。</p>
 *
 * <p>按记录的 {@code time}（数据时点）判断而非 editTime：标记记录事后补录
 * （如 17:41 的「开始」20:01 才录入）也按 time 生效，配合周期扫描可自动补偿。</p>
 *
 * <p>边界：T 恰好等于「开始」时点 → 窗口内；T 恰好等于「暂停」时点 → 窗口外。</p>
 */
public final class StartPauseGate {

    /** 门槛编码：压力调整开始/暂停标记 */
    public static final String CODE = "param_压力调整";

    /** 开始标记值 */
    public static final String VALUE_START = "开始";

    /** 暂停标记值 */
    public static final String VALUE_PAUSE = "暂停";

    private StartPauseGate() {
    }

    /**
     * 判断目标时点 T 是否处于「开始~暂停」窗口内。
     *
     * @param gateRecords 该患者 param_压力调整 的记录（可为 null 或空）
     * @param targetTime  目标时点
     * @return true=窗口内（应同步）；false=窗口外（不同步）
     */
    public static boolean isInWindow(List<Bedside> gateRecords, Date targetTime) {
        if (gateRecords == null || gateRecords.isEmpty() || targetTime == null) {
            return false;
        }
        // 最近一条 ≤T 的有效标记（time 优先、editTime 兜底，同多次补录取最新）
        Bedside latestMarker = gateRecords.stream()
                .filter(b -> Boolean.TRUE.equals(b.getValid()))
                .filter(b -> b.getTime() != null && !b.getTime().after(targetTime))
                .filter(b -> VALUE_START.equals(b.getStrVal()) || VALUE_PAUSE.equals(b.getStrVal()))
                .max(Comparator
                        .comparing(Bedside::getTime, Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(Bedside::getEditTime, Comparator.nullsLast(Comparator.naturalOrder())))
                .orElse(null);
        // 最近标记是「开始」→ 窗口内；是「暂停」或无标记 → 窗口外
        return latestMarker != null && VALUE_START.equals(latestMarker.getStrVal());
    }
}
