package com.digixmed.icu.viform.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * IBP 部位前推补写配置（application.yml 中的 {@code ibp-position-sync} 段）。
 *
 * <p>只针对 param_ibp部位：时点后 {@code delayMinutes} 分钟才开始回传
 * （如 02:00 的检查点 02:05 开始），且要求对应时点的 param_ibp_s 有数据才同步；
 * param_ibp_s 迟到时由周期扫描在回溯窗口内自动补偿。</p>
 */
@Data
@ConfigurationProperties(prefix = "ibp-position-sync")
public class IbpPositionSyncProperties {

    /** 总开关 */
    private boolean enabled = true;

    /** 时区，默认 Asia/Shanghai */
    private String timezone = "Asia/Shanghai";

    /** 系统写入账号 ID */
    private String editUser = "6a1f9f01e467916d244bbdaa";

    /** 检查点时间点（HH:mm），与 temperature-nibp 组的时间点保持一致 */
    private List<String> checkpointTimes = new ArrayList<>(Arrays.asList(
            "02:00", "06:00", "10:00", "14:00", "18:00", "22:00"));

    /** 时点后延迟分钟数：02:00 的检查点在 02:05 开始回传 */
    private int delayMinutes = 5;

    /** 补偿回溯窗口（小时）：窗口内未完成的检查点每轮扫描持续重试 */
    private int lookbackHours = 24;
}
