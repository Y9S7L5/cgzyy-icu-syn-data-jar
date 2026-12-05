// bedside_sync_log 止血迁移脚本（生产库执行）
// 作用：清理 result=SKIP 重复日志 + 创建局部唯一索引 idx_param_dedup
// 执行：mongo <生产库连接串> bedside_sync_log_dedup_and_index.js
// 幂等：可重复执行（无重复则删除数为0；索引已存在则跳过）
//
// 背景：check-then-insert 竞态产生重复 SKIP 日志，
//       findByPidAndCodeAndTargetTimePoint 的 one() 遇多条抛
//       IncorrectResultSizeDataAccessException 导致同步中断。
//       SUCCESS 日志按变动跟随设计允许同键多条，不受索引约束。

var coll = db.getSiblingDB(db.getName()).bedside_sync_log;

// ── 1. 清理 result=SKIP 重复（每组保留最早一条）──────────────────────
var groups = coll.aggregate([
    { $match: { result: "SKIP" } },
    { $group: { _id: { pid: "$pid", code: "$code", t: "$targetTimePoint" },
                ids: { $push: "$_id" }, n: { $sum: 1 } } },
    { $match: { n: { $gt: 1 } } }
]).toArray();

var toDelete = [];
groups.forEach(function (g) {
    g.ids.sort();  // ObjectId 字符串序=插入时间序，保留最早的
    for (var i = 1; i < g.ids.length; i++) toDelete.push(g.ids[i]);
});

print("[1] SKIP重复组=" + groups.length + ", 待删除=" + toDelete.length);
var deleted = 0;
for (var i = 0; i < toDelete.length; i += 500) {
    var r = coll.deleteMany({ _id: { $in: toDelete.slice(i, i + 500) } });
    deleted += r.deletedCount;
}
print("[1] 已删除=" + deleted);

var remain = coll.aggregate([
    { $match: { result: "SKIP" } },
    { $group: { _id: { pid: "$pid", code: "$code", t: "$targetTimePoint" }, n: { $sum: 1 } } },
    { $match: { n: { $gt: 1 } } }
]).toArray().length;
print("[1] 剩余SKIP重复组=" + remain + (remain === 0 ? " ✓" : " ✗ 请排查后重跑"));

// ── 2. 建局部唯一索引（只约束 result=SKIP）──────────────────────────
var existing = coll.getIndexes().filter(function (i) { return i.name === "idx_param_dedup"; });
if (existing.length > 0) {
    print("[2] idx_param_dedup 已存在，跳过: " + JSON.stringify(existing[0]));
} else {
    // 建索引前再校验一次，防止清理后又有新并发写入
    var recheck = coll.aggregate([
        { $match: { result: "SKIP" } },
        { $group: { _id: { pid: "$pid", code: "$code", t: "$targetTimePoint" }, n: { $sum: 1 } } },
        { $match: { n: { $gt: 1 } } }
    ]).toArray().length;
    if (recheck > 0) {
        print("[2] ✗ 仍有 " + recheck + " 组重复，索引会创建失败，请重跑本脚本");
    } else {
        var res = coll.createIndex(
            { pid: 1, code: 1, targetTimePoint: 1 },
            { unique: true, name: "idx_param_dedup",
              partialFilterExpression: { result: "SKIP" } }
        );
        print("[2] createIndex ok=" + res.ok + " ✓");
    }
}

// ── 3. 验证 ────────────────────────────────────────────────────────
print("[3] 索引列表:");
coll.getIndexes().forEach(function (i) {
    print("    " + i.name + " " + JSON.stringify(i.key)
        + (i.unique ? " UNIQUE" : "")
        + (i.partialFilterExpression ? " PARTIAL:" + JSON.stringify(i.partialFilterExpression) : ""));
});

var sample = coll.findOne({ result: "SKIP" });
if (sample) {
    try {
        coll.insertOne({ pid: sample.pid, code: sample.code,
                         targetTimePoint: sample.targetTimePoint,
                         result: "SKIP", syncType: "TEST_VERIFY" });
        print("[3] ✗ 唯一性验证失败：重复 SKIP 竟然插入成功！");
    } catch (e) {
        print("[3] 唯一性验证通过：重复 SKIP 被拒绝 ✓");
    }
    coll.deleteMany({ syncType: "TEST_VERIFY" });
}
print("完成。");
