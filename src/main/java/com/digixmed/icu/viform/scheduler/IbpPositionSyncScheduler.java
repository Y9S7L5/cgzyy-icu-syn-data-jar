package com.digixmed.icu.viform.scheduler;

import com.digixmed.icu.viform.config.IbpPositionSyncProperties;
import com.digixmed.icu.viform.service.IbpPositionSyncService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Date;
import java.util.Map;

/**
 * IBP 部位前推补写调度器（只针对 param_ibp部位）。
 *
 * <p>两个独立任务：</p>
 * <ul>
 *   <li><b>定时回传</b>：每分钟检查是否命中「时点 + delayMinutes」，命中立即同步该检查点
 *       （02:00 的检查点 02:05 整回传，不等扫描轮询）</li>
 *   <li><b>补偿扫描</b>：每 3 分钟独立扫描一次回溯窗口内的未完成检查点，
 *       param_ibp_s 迟到录入的自动补上，<b>不等下一轮定时任务</b></li>
 * </ul>
 *
 * <p>幂等由 {@link IbpPositionSyncService} 变动跟随保证，两个任务重叠执行也安全。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "ibp-position-sync.enabled", havingValue = "true", matchIfMissing = true)
public class IbpPositionSyncScheduler {

    private final IbpPositionSyncService ibpPositionSyncService;
    private final IbpPositionSyncProperties properties;

    // ==================== 定时回传（时点后 delay 分钟精确触发） ====================

    /**
     * 每分钟检查：当前分钟 == 时点 + delayMinutes 时，立即同步该检查点。
     * 示例（delayMinutes=5）：02:05 回传 02:00、06:05 回传 06:00、…、22:05 回传 22:00。
     */
    @Scheduled(cron = "${ibp-position-sync.trigger-cron:0 * * * * *}")
    public void triggerOnSchedule() {
        ZoneId zone = ZoneId.of(properties.getTimezone());
        ZonedDateTime now = ZonedDateTime.now(zone);
        LocalTime nowTime = now.toLocalTime();

        for (String timeStr : properties.getCheckpointTimes()) {
            LocalTime timePoint = LocalTime.parse(timeStr);
            LocalTime triggerTime = timePoint.plusMinutes(properties.getDelayMinutes());

            // 精确匹配当前分钟 == 触发分钟（时点后 delay 分钟整）
            if (nowTime.getHour() != triggerTime.getHour()
                    || nowTime.getMinute() != triggerTime.getMinute()) {
                continue;
            }

            Date checkpoint = Date.from(
                    ZonedDateTime.of(now.toLocalDate(), timePoint, zone).toInstant());
            log.info("[IbpScheduler] 定时回传触发 checkpoint={}", checkpoint);
            try {
                Map<String, Integer> stats = ibpPositionSyncService.syncCheckpoint(checkpoint);
                log.info("[IbpScheduler] 定时回传完成: {}", stats);
            } catch (Exception e) {
                log.error("[IbpScheduler] 定时回传异常 checkpoint={}", checkpoint, e);
            }
        }
    }

    // ==================== 补偿扫描（每 3 分钟独立执行） ====================

    /**
     * 补偿任务：每 3 分钟扫描回溯窗口（默认 24h）内全部合格检查点，
     * 门槛未过/无源数据的挂起重试，param_ibp_s 迟到录入后自动补上。
     */
    @Scheduled(cron = "${ibp-position-sync.compensate-cron:0 */3 * * * *}")
    public void compensate() {
        try {
            Map<String, Integer> stats = ibpPositionSyncService.scanAndSync();
            if (stats.getOrDefault("total", 0) > 0) {
                log.info("[IbpScheduler] 补偿扫描完成: {}", stats);
            }
        } catch (Exception e) {
            log.error("[IbpScheduler] 补偿扫描异常", e);
        }
    }
}
