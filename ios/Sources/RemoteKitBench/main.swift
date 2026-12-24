// RemoteKitBench —— 无头、非门禁的性能基准 lane。
//
// 入口：`make bench`（= `cd ios && swift run -c release RemoteKitBench`）。
// 只跑 release 产物；debug/-Onone 的数字不算数。本轮只出诊断数字：不设阈值、
// 不做门禁判断、不写结果文件。
//
// 四条路径的等价物、计时区间与排除了什么，逐条写在 Scenarios.swift 各场景的
// 注释块里；合成输入逐个写在 Fixtures.swift 里。
import Foundation

print(Report.header())
for path in Scenarios.all() {
  print(Report.render(path))
}
print(Report.footer())
