import Foundation

extension BillingSnapshot {
    var usedTrafficFraction: Double? {
        let used = metric("已用流量")
        let left = metric("可用流量")
        guard used.unit == left.unit, TrafficPoint.units.contains(used.unit),
              TrafficPoint.decimal(used.value), TrafficPoint.decimal(left.value),
              let amount = Double(used.value), let remaining = Double(left.value) else { return nil }
        let total = amount + remaining
        return total > 0 ? amount / total : nil
    }
}

struct TrafficPoint: Codable, Equatable, Sendable {
    let day: String
    let at: Date
    let value: String
    let unit: String
    var available: String?
    var fell = false
    var unitChanged = false
    var time: String { ShanghaiClock.format(at, "M/d HH:mm") }
    var amount: Decimal { Decimal(string: value, locale: Locale(identifier: "en_US_POSIX"))! }
    var availableAmount: Decimal? {
        guard let available, available != "不限量" else { return nil }
        return Decimal(string: available, locale: Locale(identifier: "en_US_POSIX"))
    }
    var availableLabel: String {
        guard let available else { return "未获取" }
        return available == "不限量" ? available : available + " " + unit
    }
    static let dayLength: TimeInterval = 86_400
    static let recentLimit = 1440
    static let units: Set<String> = ["B", "KB", "MB", "GB", "TB", "KiB", "MiB", "GiB", "TiB"]
    static func decimal(_ text: String) -> Bool {
        text.range(of: #"\A[0-9]{1,18}(?:[.][0-9]{1,12})?\z"#, options: .regularExpression) != nil &&
            Decimal(string: text, locale: Locale(identifier: "en_US_POSIX")) != nil
    }
    var valid: Bool {
        guard at.timeIntervalSince1970 > 0, at.timeIntervalSince1970.isFinite,
              Self.units.contains(unit),
              Self.decimal(value), available.map({ $0 == "不限量" || Self.decimal($0) }) ?? true else { return false }
        return day == ShanghaiClock.day(at)
    }
    init?(_ snapshot: BillingSnapshot) {
        guard snapshot.notice == nil, snapshot.sessionExpired != true else { return nil }
        let metric = snapshot.metric("已用流量")
        day = ShanghaiClock.day(snapshot.queriedAt)
        at = snapshot.queriedAt
        value = metric.value
        unit = metric.unit
        let left = snapshot.metric("可用流量")
        if left.value == "不限量" || (left.unit == unit && Self.decimal(left.value)) { available = left.value }
        guard valid else { return nil }
    }
    func merging(into points: [Self]) -> [Self] {
        guard let last = points.last else { return [self] }
        guard at > last.at else { return points }
        let sameDay = day == last.day
        let sameMonth = day.prefix(7) == last.day.prefix(7)
        var next = self
        next.fell = (sameDay && last.fell) || (sameMonth && unit == last.unit && amount < last.amount)
        next.unitChanged = (sameDay && last.unitChanged) || (sameMonth && unit != last.unit)
        return points + [next]
    }
    static func trimmed(_ points: [Self], now: Date, first: String) -> [Self] {
        if let last = points.last, last.at > now { return points }
        let kept = points.filter { $0.day >= first }
        return kept.indices.compactMap { index in
            let p = kept[index]
            let recent = now.timeIntervalSince(p.at) <= dayLength && index >= kept.count - recentLimit
            return recent || index + 1 == kept.count || kept[index + 1].day != p.day ? p : nil
        }
    }
}

struct TrafficDay: Identifiable {
    let id: String
    let date: String
    var point: TrafficPoint?
    var change: String?
    var availableChange: String?
    var previousTime: Date?
    var from: String? { previousTime.map { ShanghaiClock.format($0, "M/d HH:mm") } }
    var connected = false
    var comparison: String? {
        guard let from, let change else { return change }
        let deltas = [availableChange.map { "可用 " + $0 }, "已用 " + change].compactMap { $0 }
        return "相比 " + from + "  " + deltas.joined(separator: " · ")
    }
    var spoken: String {
        guard let point else { return date + "，当天无记录" }
        return [point.time, "可用流量 " + point.availableLabel, "已用流量 \(point.value) \(point.unit)", comparison]
            .compactMap { $0 }.joined(separator: "，")
    }
    static func window(_ points: [TrafficPoint], ending now: Date, hourly: Bool) -> [Self] {
        let calendar = ShanghaiClock.calendar
        let visible = points.filter { $0.at <= now }
        var days: [Self] = []
        var previous: TrafficPoint?
        if hourly {
            for point in visible where now.timeIntervalSince(point.at) <= TrafficPoint.dayLength {
                var row = Self(id: String(point.at.timeIntervalSince1970), date: point.day, point: point)
                row.compare(previous, adjacent: true, hourly: true)
                days.append(row)
                previous = point
            }
        } else {
            let byDay = Dictionary(visible.map { ($0.day, $0) }, uniquingKeysWith: { _, last in last })
            for offset in -29...0 {
                guard let date = calendar.date(byAdding: .day, value: offset, to: now) else { continue }
                let id = ShanghaiClock.day(date)
                let label = "\(calendar.component(.month, from: date))/\(calendar.component(.day, from: date))"
                var row = Self(id: id, date: label, point: byDay[id])
                if let point = row.point {
                    row.compare(previous, adjacent: days.last?.point != nil, hourly: false)
                    previous = point
                }
                days.append(row)
            }
        }
        return days
    }
    private mutating func compare(_ last: TrafficPoint?, adjacent: Bool, hourly: Bool) {
        guard let point else { return }
        if let last, last.day.prefix(7) != point.day.prefix(7) { change = "跨月，未计算变化" }
        else if !hourly && point.fell { change = "已用读数回落，可能已重置" }
        else if let last {
            if (!hourly && point.unitChanged) || last.unit != point.unit { change = "单位变化，未计算变化" }
            else if point.amount < last.amount { change = "已用读数回落，可能已重置" }
            else {
                func signed(_ delta: Decimal) -> String {
                    (delta < 0 ? "" : "+") + NSDecimalNumber(decimal: delta).stringValue + " " + point.unit
                }
                change = signed(point.amount - last.amount)
                if let left = point.availableAmount, let previousLeft = last.availableAmount {
                    availableChange = signed(left - previousLeft)
                }
                previousTime = last.at
                connected = adjacent
            }
        }
    }
}

struct TrafficForecast {
    let title: String
    let detail: String
    var enough: Bool?
    var dailyBudget: String?
    var shortTitle: String?
    var summary: String { shortTitle ?? title }

    static func estimate(_ points: [TrafficPoint], now: Date) -> Self {
        let month = ShanghaiClock.calendar.dateInterval(of: .month, for: now)!
        let current = points.filter { $0.at >= month.start && $0.at <= now }
        guard let last = current.last else { return Self(title: "本月暂无记录", detail: "每月 1 日重置，查询资费后可估算。") }
        guard now.timeIntervalSince(last.at) <= TrafficPoint.dayLength else {
            return Self(title: "需要更新读数", detail: "上次查询已超过 24 小时，请刷新资费。", shortTitle: "请刷新资费")
        }
        if last.available == "不限量" { return Self(title: "本月不限量", detail: "学校显示可用流量不限量。", enough: true) }
        guard let left = last.availableAmount else {
            return Self(title: "暂时无法预测", detail: "需要同次查询中单位一致的已用和可用流量。")
        }
        let calendar = ShanghaiClock.calendar
        let queryDay = calendar.startOfDay(for: last.at)
        let daysLeft = calendar.dateComponents([.day], from: queryDay, to: month.end).day!
        var share = left / Decimal(daysLeft)
        var allowance = Decimal()
        NSDecimalRound(&allowance, &share, 2, .down)
        let amount = left > 0 && allowance == 0 ? "<0.01" : NSDecimalNumber(decimal: allowance).stringValue
        let budget = "每天可用 " + amount + " " + last.unit
        if left == 0 {
            return Self(title: "可用流量已用完", detail: "每月 1 日重置。", enough: false, dailyBudget: budget, shortTitle: "流量已用完")
        }
        var daily: [TrafficPoint] = []
        for p in current {
            if daily.last?.day == p.day { daily.removeLast() }
            daily.append(p)
        }
        let boundary = daily.indices.last { index in
            let p = daily[index]
            if p.fell || p.unitChanged { return true }
            return index > 0 && (daily[index-1].unit != p.unit || daily[index-1].amount > p.amount)
        }
        let base = daily.dropFirst(boundary ?? 0).first { p in
            let seconds = last.at.timeIntervalSince(p.at)
            return seconds >= TrafficPoint.dayLength && seconds <= 7 * TrafficPoint.dayLength
        }
        if base == nil && (boundary != nil || last.at.timeIntervalSince(month.start) < TrafficPoint.dayLength) {
            return Self(title: "正在积累数据", detail: "积累满 24 小时的用量后，请再查一次资费。", dailyBudget: budget)
        }
        let span = Decimal(last.at.timeIntervalSince(base?.at ?? month.start))
        let used = last.amount - (base?.amount ?? 0)
        let basis = base == nil ? "本月" : "近期"
        let rate = used * 86400 / span
        let balance = left * span - used * Decimal(month.end.timeIntervalSince(last.at))
        let enough = balance >= 0
        let margin = abs(balance) / span
        let outcome = enough ? "月底约剩" : "预计还差"
        let detail = "\(basis)日均 \(pretty(rate)) \(last.unit) · \(outcome) \(pretty(margin)) \(last.unit)"
        if enough {
            return Self(title: "预计能用到月底", detail: detail, enough: true, dailyBudget: budget, shortTitle: "预计够用到月底")
        }
        let seconds = NSDecimalNumber(decimal: left * span / used).doubleValue
        let exhaustion = min(last.at.addingTimeInterval(seconds), month.end.addingTimeInterval(-0.001))
        let day = String(calendar.component(.day, from: exhaustion))
        let title = exhaustion <= now ? "预计已于 " + day + " 日用完" : "预计 " + day + " 日用完"
        let summary = exhaustion <= now ? "预计已用完" : "预计" + day + "日用完"
        return Self(title: title, detail: detail, enough: false, dailyBudget: budget, shortTitle: summary)
    }
    private static func pretty(_ value: Decimal) -> String {
        if value > 0 && value < 0.01 { return "<0.01" }
        var result = Decimal(), source = value
        NSDecimalRound(&result, &source, 2, .plain)
        return NSDecimalNumber(decimal: result).stringValue
    }
}

struct TrafficHistory: Sendable {
    let owner: String
    var points: [TrafficPoint] = []
    var warning: String?
}

// Owned by the account actor. No suspension between identity checks and the atomic file replacement.
final class TrafficStore {
    private struct Archive: Codable {
        var schema: Int
        var accounts: [String: [TrafficPoint]]
    }
    private let file = VaultFile(name: "billing-traffic.vault", keyName: "billing.traffic.v1", limit: 1024 * 1024)
    private var failed = Set<String>()
    private func read() throws -> Archive {
        guard let data = try file.read() else { return Archive(schema: 1, accounts: [:]) }
        let archive = try ModelCoding.decode(Archive.self, data)
        guard (1...2).contains(archive.schema) else { throw AppError.storage }
        for (owner, points) in archive.accounts {
            guard !owner.isEmpty, owner.count <= 128, points.count <= (archive.schema == 1 ? 30 : TrafficPoint.recentLimit + 30), points.allSatisfy({ $0.valid }),
                  zip(points, points.dropFirst()).allSatisfy({ $0.0.at < $0.1.at && (archive.schema == 2 || $0.0.day < $0.1.day) }) else { throw AppError.storage }
        }
        return archive
    }
    func reset() {
        try? file.reset()
        failed.removeAll()
    }
    @discardableResult
    func update(owners: Set<String>, owner: String? = nil, new: TrafficPoint? = nil,
                lease: OperationLease? = nil) -> TrafficHistory? {
        failed.formIntersection(owners)
        if owners.isEmpty { reset(); return nil }
        guard owner.map({ owners.contains($0) }) ?? true else { return nil }
        let original: Archive
        do { original = try read() }
        catch { return owner.map { TrafficHistory(owner: $0, warning: "流量记录无法读取") } }
        let now = Date()
        let today = ShanghaiClock.day(now)
        guard let first = ShanghaiClock.addDays(-29, to: today) else { return nil }
        let window = first...today
        var archive = original
        archive.accounts = original.accounts.filter { owners.contains($0.key) }
            .mapValues { TrafficPoint.trimmed($0, now: now, first: first) }.filter { !$0.value.isEmpty }
        let before = owner.flatMap { archive.accounts[$0] } ?? []
        if let owner, let new, window.contains(new.day), new.at <= now {
            archive.accounts[owner] = TrafficPoint.trimmed(new.merging(into: before), now: now, first: first)
        }
        if archive.accounts != original.accounts {
            do {
                archive.schema = 2
                let bytes = try ModelCoding.encode(archive)
                guard !Task.isCancelled, lease?.isValid != false else { return nil }
                if archive.accounts.isEmpty { try file.remove() }
                else { try file.save(bytes, whileValid: { !Task.isCancelled && lease?.isValid != false }) }
                if let owner, before != archive.accounts[owner] { failed.remove(owner) }
            } catch {
                if let owner { failed.insert(owner) } else { failed.formUnion(owners) }
                return owner.map { TrafficHistory(owner: $0, points: before, warning: "流量记录未能保存") }
            }
        }
        guard let owner else { return nil }
        return TrafficHistory(owner: owner, points: archive.accounts[owner] ?? [],
                              warning: failed.contains(owner) ? "流量记录未能保存" : nil)
    }
}
