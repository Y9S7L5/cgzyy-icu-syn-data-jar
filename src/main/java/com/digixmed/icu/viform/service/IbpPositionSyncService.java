package com.digixmed.icu.viform.service;

import com.digixmed.icu.viform.config.IbpPositionSyncProperties;
import com.digixmed.icu.viform.entity.Bedside;
import com.digixmed.icu.viform.entity.BedsideHistory;
import com.digixmed.icu.viform.entity.BedsideSyncLog;
import com.digixmed.icu.viform.entity.Patient;
import com.digixmed.icu.viform.repository.smartcare.BedsideRepository;
import com.digixmed.icu.viform.repository.smartcare.BedsideSyncLogRepository;
import com.digixmed.icu.viform.repository.smartcare.PatientRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * IBP 部位前推补写同步服务（param_ibp部位）。
 *
 * <p>与 {@link ParamTimedSyncService} 的区别（只针对 param_ibp部位）：</p>
 * <ul>
 *   <li>触发时机：时点后 delayMinutes 分钟由定时任务精确触发（02:00 的检查点 02:05 回传）</li>
 *   <li>门槛判断：对应时点的 param_ibp_s 必须有有效数据（valid 且有值）才同步，没有就挂起</li>
 *   <li>补偿机制：独立补偿任务每 3 分钟扫描一次回溯窗口内的未完成检查点，
 *       param_ibp_s 迟到录入后自动补上，不等下一轮定时任务
 *       （门槛通过前不写入，通过后写入；变动跟随保证幂等，重复扫描安全）</li>
 *   <li>源值取「检查点及之前」最新一条有效 param_ibp部位 记录，
 *       补偿回填不会把检查点之后才记录的值写进历史时点</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class IbpPositionSyncService {

    /** 门槛编码：对应时点有数据才回传 IBP 部位 */
    public static final String CODE_GATE = "param_ibp_s";

    /** 目标编码：IBP 部位 */
    public static final String CODE_TARGET = "param_ibp部位";

    private final PatientRepository patientRepository;
    private final BedsideRepository bedsideRepository;
    private final BedsideSyncLogRepository syncLogRepository;
    private final IbpPositionSyncProperties properties;
    private final MongoTemplate smartCareMongoTemplate;
    private final PatientExitStatusService exitStatusService;

    /** 防重入锁 */
    private final AtomicBoolean running = new AtomicBoolean(false);

    private static final String STATUS_ADMITTED = "admitted";

    /** 已记录过 SKIP 日志的 (pid|检查点毫秒)：每进程只记一条，避免周期扫描刷屏 */
    private final Set<String> skipLoggedKeys = ConcurrentHashMap.newKeySet();

    // ══════════════════════════════════════════════════════════════
    //  主入口
    // ══════════════════════════════════════════════════════════════

    /**
     * 补偿扫描：回溯窗口内全部合格检查点重试（每 3 分钟一轮，不等下一轮定时任务）。
     *
     * @return 统计：total/success/skip/fail
     */
    public Map<String, Integer> scanAndSync() {
        ZonedDateTime now = ZonedDateTime.now(ZoneId.of(properties.getTimezone()));
        List<Date> checkpoints = resolveEligibleCheckpoints(now,
                properties.getCheckpointTimes(), properties.getDelayMinutes(), properties.getLookbackHours());
        return syncCheckpoints(checkpoints);
    }

    /**
     * 定时触发：立即同步指定检查点（时点后 delayMinutes 分钟由调度器精确触发，如 02:05 → 02:00）。
     *
     * @return 统计：total/success/skip/fail
     */
    public Map<String, Integer> syncCheckpoint(Date checkpoint) {
        return syncCheckpoints(Collections.singletonList(checkpoint));
    }

    /** 同步指定检查点集合（定时触发传单个，补偿扫描传窗口内全部）。 */
    private Map<String, Integer> syncCheckpoints(List<Date> checkpoints) {
        if (!running.compareAndSet(false, true)) {
            log.warn("[IbpPositionSync] 上一轮任务尚未完成，跳过本次");
            return Map.of("total", 0, "success", 0, "skip", 0, "fail", 0);
        }

        int total = 0, success = 0, skip = 0, fail = 0;
        try {
            if (checkpoints.isEmpty()) {
                return Map.of("total", 0, "success", 0, "skip", 0, "fail", 0);
            }

            // 2. 在院已入科患者
            List<Patient> patients = patientRepository.findByStatus(STATUS_ADMITTED).stream()
                    .filter(p -> StringUtils.hasText(p.getId()))
                    .filter(p -> p.getIcuAdmissionTime() != null)
                    .collect(Collectors.toList());
            if (patients.isEmpty()) {
                return Map.of("total", 0, "success", 0, "skip", 0, "fail", 0);
            }

            List<String> pids = patients.stream()
                    .map(Patient::getId)
                    .collect(Collectors.toList());
            Date earliestAdmission = patients.stream()
                    .map(Patient::getIcuAdmissionTime)
                    .filter(Objects::nonNull)
                    .min(Date::compareTo)
                    .orElse(new Date());

            // 3. 门槛数据：检查点上的 param_ibp_s（valid 且有值）
            List<Bedside> gateRecords = bedsideRepository.findByPidInAndCodeAndTimeIn(pids, CODE_GATE, checkpoints);
            Set<String> gateKeys = new HashSet<>();
            for (Bedside b : gateRecords) {
                if (Boolean.TRUE.equals(b.getValid()) && hasValue(b) && b.getTime() != null) {
                    gateKeys.add(minuteKey(b.getPid(), b.getTime()));
                }
            }

            // 4. 目标/源数据：param_ibp部位（入科后全部，含检查点上的现值）
            List<Bedside> targetRecords = bedsideRepository.findByPidInAndCodeAndTimeAfter(
                    pids, CODE_TARGET, earliestAdmission);
            Map<String, List<Bedside>> recordsByPid = new HashMap<>();
            for (Bedside b : targetRecords) {
                if (StringUtils.hasText(b.getPid())) {
                    recordsByPid.computeIfAbsent(b.getPid(), k -> new ArrayList<>()).add(b);
                }
            }

            // 5. 患者 × 检查点逐个处理
            // [需求] 2026-12-24: 退出状态限制——出院/转出/死亡 之后的检查点不再同步
            Map<String, Date> exitCutoffs = exitStatusService.findExitCutoffs(pids);

            for (Patient patient : patients) {
                List<Bedside> records = recordsByPid.getOrDefault(patient.getId(), Collections.emptyList());
                for (Date checkpoint : checkpoints) {
                    total++;
                    if (checkpoint.before(patient.getIcuAdmissionTime())) {
                        skip++;
                        continue;
                    }
                    if (PatientExitStatusService.isAfterExit(checkpoint, exitCutoffs.get(patient.getId()))) {
                        skip++;
                        continue;
                    }
                    try {
                        if (processOne(patient, checkpoint, gateKeys, records)) {
                            success++;
                        } else {
                            skip++;
                        }
                    } catch (Exception e) {
                        fail++;
                        log.error("[IbpPositionSync] 同步异常 pid={}, checkpoint={}",
                                patient.getId(), checkpoint, e);
                        saveFailLog(patient, checkpoint, e.getMessage());
                    }
                }
            }

            log.info("[IbpPositionSync] 扫描完成: total={}, success={}, skip={}, fail={}",
                    total, success, skip, fail);
            return Map.of("total", total, "success", success, "skip", skip, "fail", fail);

        } finally {
            running.set(false);
        }
    }

    // ══════════════════════════════════════════════════════════════
    //  单个 (患者, 检查点)
    // ══════════════════════════════════════════════════════════════

    /**
     * 处理单个 (患者, 检查点)。
     *
     * @return true=已同步/现值已一致，false=跳过（门槛未过或无源数据，等待补偿）
     */
    private boolean processOne(Patient patient, Date checkpoint,
                               Set<String> gateKeys, List<Bedside> records) {
        String pid = patient.getId();

        // --- 门槛：对应时点的 param_ibp_s 有有效数据才回传 ---
        if (!gateKeys.contains(minuteKey(pid, checkpoint))) {
            log.debug("[IbpPositionSync] 门槛未过，挂起 pid={}, checkpoint={}, 等待 param_ibp_s 补录",
                    pid, checkpoint);
            skipLogOnce(pid, checkpoint, "param_ibp_s 该时点无有效数据，挂起等待补偿");
            return false;
        }

        // --- 源：检查点及之前最新一条有效 param_ibp部位 ---
        //     只取 time ≤ 检查点，补偿回填不会把检查点之后才记录的值写进历史时点
        Bedside source = records.stream()
                .filter(b -> Boolean.TRUE.equals(b.getValid()))
                .filter(this::hasValue)
                .filter(b -> b.getTime() != null && !b.getTime().after(checkpoint))
                .max(Comparator
                        .comparing(Bedside::getTime, Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(Bedside::getEditTime, Comparator.nullsLast(Comparator.naturalOrder())))
                .orElse(null);
        if (source == null) {
            skipLogOnce(pid, checkpoint, "无可用源数据（检查点前无有效 param_ibp部位 记录）");
            return false;
        }

        // --- 变动跟随：现值与源值四字段全同则不写 ---
        Bedside target = records.stream()
                .filter(b -> checkpoint.equals(b.getTime()))
                .findFirst()
                .orElse(null);
        if (target != null
                && Objects.equals(target.getStrVal(), source.getStrVal())
                && Objects.equals(target.getFVal(), source.getFVal())
                && Objects.equals(target.getValid(), source.getValid())
                && Objects.equals(target.getRemark(), source.getRemark())) {
            skipLogOnce(pid, checkpoint, "现值与源值相同(变动跟随no-op)");
            return true;
        }

        // --- Upsert (pid, param_ibp部位, 检查点) ---
        Query query = new Query(Criteria.where("pid").is(pid)
                .and("code").is(CODE_TARGET)
                .and("time").is(checkpoint));

        BedsideHistory syncHistory = new BedsideHistory();
        syncHistory.setTime(new Date());
        syncHistory.setAccountId(properties.getEditUser());
        syncHistory.setDesc("系统定时同步-IBP部位前推补写");

        Update update = new Update()
                .set("strVal", source.getStrVal())          // 跟随源
                .set("fVal", source.getFVal())              // 跟随源
                .set("valid", source.getValid())            // 跟随源
                .set("remark", source.getRemark())          // 跟随源
                .set("synRemark", "系统定时同步-IBP部位")     // 程序固定
                .set("editUser", properties.getEditUser())  // 程序固定
                .set("editTime", new Date())                // 同步元数据
                .set("history", Collections.singletonList(syncHistory))
                .setOnInsert("_class", Bedside.BEDSIDE_CLASS);

        smartCareMongoTemplate.upsert(query, update, Bedside.class);

        Bedside upserted = smartCareMongoTemplate.findOne(query, Bedside.class);
        String generatedId = upserted != null ? upserted.getId() : null;

        // --- 同步日志（sourceKey=null：唯一稀疏索引下允许变动重写）---
        BedsideSyncLog syncLog = buildLog(patient, checkpoint,
                generatedId, BedsideSyncLog.RESULT_SUCCESS,
                "源记录 id=" + source.getId() + ", time=" + source.getTime()
                        + ", 门槛=param_ibp_s@" + checkpoint);
        syncLogRepository.save(syncLog);
        // 成功后同一检查点的后续 no-op 不再记 SKIP 日志
        skipLoggedKeys.add(minuteKey(pid, checkpoint));

        log.info("[IbpPositionSync] 回传成功 pid={}, checkpoint={}, value={}, sourceTime={}",
                pid, checkpoint, source.getStrVal(), source.getTime());
        return true;
    }

    // ══════════════════════════════════════════════════════════════
    //  检查点计算
    // ══════════════════════════════════════════════════════════════

    /**
     * 计算当前时刻可处理的检查点列表。
     *
     * <p>合格条件：{@code 检查点 + delayMinutes ≤ now}（时点后 delay 分钟才开始回传）
     * 且 {@code 检查点 ≥ now - lookbackHours}（补偿回溯窗口内）。
     * 未到回传时刻的检查点不返回；窗口内已过的检查点全部返回（由门槛/变动跟随决定是否真正写入）。</p>
     */
    static List<Date> resolveEligibleCheckpoints(ZonedDateTime now,
                                                 List<String> checkpointTimes,
                                                 int delayMinutes,
                                                 int lookbackHours) {
        ZonedDateTime windowStart = now.minusHours(lookbackHours);
        List<Date> result = new ArrayList<>();
        LocalDate firstDay = windowStart.toLocalDate();
        LocalDate lastDay = now.toLocalDate();
        for (LocalDate day = firstDay; !day.isAfter(lastDay); day = day.plusDays(1)) {
            for (String timeStr : checkpointTimes) {
                LocalTime timePoint = LocalTime.parse(timeStr);
                ZonedDateTime checkpoint = ZonedDateTime.of(day, timePoint, now.getZone());
                if (checkpoint.plusMinutes(delayMinutes).isAfter(now)) {
                    continue; // 未到回传时刻（时点后 delay 分钟内）
                }
                if (checkpoint.isBefore(windowStart)) {
                    continue; // 超出补偿回溯窗口
                }
                result.add(Date.from(checkpoint.toInstant()));
            }
        }
        return result;
    }

    // ══════════════════════════════════════════════════════════════
    //  日志工具方法
    // ══════════════════════════════════════════════════════════════

    /**
     * SKIP 日志每个 (pid, 检查点) 最多写一条（内存去重 + 已有任意日志则不补记），
     * 避免周期扫描每轮刷屏。
     */
    private void skipLogOnce(String pid, Date checkpoint, String message) {
        if (!skipLoggedKeys.add(minuteKey(pid, checkpoint))) {
            return;
        }
        if (syncLogRepository.findFirstByPidAndCodeAndTargetTimePoint(pid, CODE_TARGET, checkpoint).isPresent()) {
            return;
        }
        BedsideSyncLog skipLog = buildLogByKey(pid, checkpoint, null, BedsideSyncLog.RESULT_SKIP, message);
        try {
            syncLogRepository.save(skipLog);
        } catch (DuplicateKeyException e) {
            // 并发下另一线程已写入同键日志（唯一索引兜底），视为已记录
            log.debug("[IbpPositionSync] 并发SKIP日志冲突，已存在 pid={}, checkpoint={}", pid, checkpoint);
        }
    }

    private void saveFailLog(Patient patient, Date checkpoint, String errorMsg) {
        BedsideSyncLog log = buildLog(patient, checkpoint, null, BedsideSyncLog.RESULT_FAIL,
                errorMsg != null ? errorMsg.substring(0, Math.min(errorMsg.length(), 500)) : "未知异常");
        syncLogRepository.save(log);
    }

    private BedsideSyncLog buildLog(Patient patient, Date checkpoint,
                                    String generatedBedsideId, String result, String message) {
        BedsideSyncLog log = buildLogByKey(patient.getId(), checkpoint, generatedBedsideId, result, message);
        log.setMrn(patient.getMrn());
        return log;
    }

    private BedsideSyncLog buildLogByKey(String pid, Date checkpoint,
                                         String generatedBedsideId, String result, String message) {
        BedsideSyncLog log = new BedsideSyncLog();
        log.setSyncType(BedsideSyncLog.TYPE_PARAM);
        log.setCode(CODE_TARGET);
        log.setPid(pid);
        // sourceKey=null：唯一稀疏索引下允许变动重写
        log.setTargetTimePoint(checkpoint);
        log.setGeneratedBedsideId(generatedBedsideId);
        log.setResult(result);
        log.setMessage(message);
        log.setSyncTime(new Date());
        return log;
    }

    // ══════════════════════════════════════════════════════════════
    //  辅助
    // ══════════════════════════════════════════════════════════════

    private String minuteKey(String pid, Date time) {
        return pid + "|" + time.getTime();
    }

    private boolean hasValue(Bedside b) {
        return StringUtils.hasText(b.getStrVal()) || StringUtils.hasText(b.getFVal());
    }
}
