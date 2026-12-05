package com.digixmed.icu.viform.repository.smartcare;

import com.digixmed.icu.viform.entity.BedsideSyncLog;
import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.Date;
import java.util.Optional;

/**
 * bedside_sync_log 集合仓库（SmartCare 库）。
 *
 * <p>承担同步幂等去重职责。</p>
 */
public interface BedsideSyncLogRepository extends MongoRepository<BedsideSyncLog, String> {

    /**
     * 按 sourceKey 查询日志：用于 Order 医嘱同步幂等。
     *
     * <p>[修改记录] 2026-12-05: 同步改为 findFirst 语义，防止历史重复数据导致
     * one() 抛 IncorrectResultSizeDataAccessException。</p>
     */
    Optional<BedsideSyncLog> findFirstBySourceKey(String sourceKey);

    /**
     * 按 (pid, code, targetTimePoint) 查询日志：用于 Param 定时同步幂等。
     *
     * <p>[修改记录] 2026-12-05: 改为 findFirst 语义——历史数据存在重复日志
     * （check-then-insert 竞态产生），findBy 的 one() 遇多条会抛
     * IncorrectResultSizeDataAccessException 导致同步中断。findFirst 只取一条，
     * 重复数据不再影响幂等判断。</p>
     */
    Optional<BedsideSyncLog> findFirstByPidAndCodeAndTargetTimePoint(String pid, String code, Date targetTimePoint);
}
