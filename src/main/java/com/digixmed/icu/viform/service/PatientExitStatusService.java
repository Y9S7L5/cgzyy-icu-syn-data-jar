package com.digixmed.icu.viform.service;

import com.digixmed.icu.viform.entity.Bedside;
import com.digixmed.icu.viform.repository.smartcare.BedsideRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.*;

/**
 * 患者退出状态（bedside code=param_病人状态）截止时间服务。
 *
 * <p>[需求] 2026-12-24: 所有同步统一限制——当病人状态为 出院/转出/死亡 时，
 * 该状态记录 time 之后的记录不再同步；若之后状态变为 转入/入院（重新收治），
 * 截止解除，恢复同步。</p>
 *
 * <p>规则：</p>
 * <ul>
 *   <li>取患者最新一条有效状态记录（valid≠false 且 strVal 非空，按 time 最新）；</li>
 *   <li>strVal ∈ {出院, 转出, 死亡} → 截止时间 = 该记录 time（含）；</li>
 *   <li>否则（入院/转入/手术/无记录）→ 无截止，正常同步；</li>
 *   <li>判定用 {@link #isAfterExit}：记录 time <b>严格晚于</b> 截止时间才跳过。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PatientExitStatusService {

    /** 病人状态 bedside code */
    public static final String CODE_PATIENT_STATUS = "param_病人状态";

    /** 退出类状态：命中后其 time 之后的记录不再同步 */
    private static final Set<String> EXIT_STATUSES = Set.of("出院", "转出", "死亡");

    private final BedsideRepository bedsideRepository;

    /**
     * 批量计算退出截止时间。
     *
     * @param pids 患者 ID 集合
     * @return pid → 截止时间（仅含处于退出状态的患者；无退出状态的 pid 不出现）
     */
    public Map<String, Date> findExitCutoffs(Collection<String> pids) {
        if (pids == null || pids.isEmpty()) {
            return Collections.emptyMap();
        }
        List<Bedside> statusRecords = bedsideRepository.findByPidInAndCodeIn(
                pids, List.of(CODE_PATIENT_STATUS));
        if (statusRecords.isEmpty()) {
            return Collections.emptyMap();
        }

        Map<String, List<Bedside>> byPid = new HashMap<>();
        for (Bedside b : statusRecords) {
            if (StringUtils.hasText(b.getPid())) {
                byPid.computeIfAbsent(b.getPid(), k -> new ArrayList<>()).add(b);
            }
        }

        Map<String, Date> result = new HashMap<>();
        for (Map.Entry<String, List<Bedside>> entry : byPid.entrySet()) {
            Date cutoff = computeExitCutoff(entry.getValue());
            if (cutoff != null) {
                result.put(entry.getKey(), cutoff);
            }
        }
        if (!result.isEmpty()) {
            log.debug("[ExitStatus] {} 名患者处于退出状态(出院/转出/死亡)，其 time 之后的记录将跳过同步", result.size());
        }
        return result;
    }

    /**
     * 单患者退出截止时间（无退出状态返回 null）。
     */
    public Date findExitCutoff(String pid) {
        if (!StringUtils.hasText(pid)) {
            return null;
        }
        return findExitCutoffs(List.of(pid)).get(pid);
    }

    /**
     * 纯计算：取最新有效状态记录，若为退出类返回其 time，否则 null。
     *
     * <p>valid=false（作废）与 strVal 空白的记录不参与判定——
     * 作废的出院记录不代表真的出院，空白记录不是状态变更。</p>
     */
    static Date computeExitCutoff(List<Bedside> statusRecords) {
        if (statusRecords == null || statusRecords.isEmpty()) {
            return null;
        }
        Bedside latest = null;
        for (Bedside b : statusRecords) {
            if (b == null || b.getTime() == null) {
                continue;
            }
            if (Boolean.FALSE.equals(b.getValid())) {
                continue;
            }
            if (!StringUtils.hasText(b.getStrVal())) {
                continue;
            }
            if (latest == null || b.getTime().after(latest.getTime())) {
                latest = b;
            }
        }
        if (latest == null) {
            return null;
        }
        String status = latest.getStrVal().trim();
        if (EXIT_STATUSES.contains(status)) {
            return latest.getTime();
        }
        return null;
    }

    /**
     * 记录 time 是否晚于退出截止时间（true = 应跳过同步）。
     *
     * @param recordTime  待同步记录的 time
     * @param exitCutoff  退出截止时间（可为 null，表示未退出）
     */
    public static boolean isAfterExit(Date recordTime, Date exitCutoff) {
        return exitCutoff != null && recordTime != null && recordTime.after(exitCutoff);
    }
}
