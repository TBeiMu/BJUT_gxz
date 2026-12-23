import Foundation

struct TrafficPoint: Codable, Equatable, Sendable {
    let day: String
    let at: Date
    let value: String
    let unit: String
    var fell = false
    var unitChanged = false
    var time: String { ShanghaiClock.format(at, "M/d HH:mm") }
    var amount: Decimal { Decimal(string: value, locale: Locale(identifier: "en_US_POSIX"))! }
    var valid: Bool {
        guard at.timeIntervalSince1970 > 0, at.timeIntervalSince1970.isFinite,
              ["B", "KB", "MB", "GB", "TB", "KiB", "MiB", "GiB", "TiB"].contains(unit),
              value.range(of: #"\A[0-9]{1,18}(?:[.][0-9]{1,12})?\z"#, options: .regularExpression) != nil,
              Decimal(string: value, locale: Locale(identifier: "en_US_POSIX")) != nil else { return false }
        return day == ShanghaiClock.day(at)
    }
    init?(_ snapshot: BillingSnapshot) {
        guard snapshot.notice == nil, snapshot.sessionExpired != true else { return nil }
        let metric = snapshot.metric("已用流量")
        day = ShanghaiClock.day(snapshot.queriedAt)
        at = snapshot.queriedAt
        value = metric.value
        unit = metric.unit
        guard valid else { return nil }
    }
    func merging(into points: [Self]) -> [Self] {
        guard let last = points.last else { return [self] }
        guard at > last.at else { return points }
        let sameDay = day == last.day
        var next = self
        next.fell = (sameDay && last.fell) || (unit == last.unit && amount < last.amount)
        next.unitChanged = (sameDay && last.unitChanged) || unit != last.unit
        return (sameDay ? Array(points.dropLast()) : points) + [next]
    }
}

struct TrafficDay: Identifiable {
    let id: String
    let date: String
    var point: TrafficPoint?
    var change: String?
    var from: String?
    var connected = false
    var spoken: String {
        guard let point else { return date + "，当天无记录" }
        return [point.time, "已用流量 \(point.value) \(point.unit)", change, from.map { "上次记录 " + $0 }]
            .compactMap { $0 }.joined(separator: "，")
    }
    static func window(_ points: [TrafficPoint], ending today: Date, count: Int) -> [Self] {
        let calendar = ShanghaiClock.calendar
        var previous: TrafficPoint?
        var days: [Self] = []
        for offset in (1 - count)...0 {
            guard let date = calendar.date(byAdding: .day, value: offset, to: today) else { continue }
            let id = ShanghaiClock.day(date)
            var day = Self(id: id, date: "\(calendar.component(.month, from: date))/\(calendar.component(.day, from: date))")
            if let point = points.first(where: { $0.day == id }) {
                day.point = point
                if point.fell {
                    let crossesMonth = previous.map { $0.day.prefix(7) != id.prefix(7) } ?? false
                    day.change = crossesMonth ? "读数回落，可能已重置。跨月，未计算变化" : "读数回落，可能已重置"
                }
                else if let last = previous {
                    if last.day.prefix(7) != id.prefix(7) { day.change = "跨月，未计算变化" }
                    else if point.unitChanged || last.unit != point.unit { day.change = "单位变化，未计算变化" }
                    else if point.amount < last.amount { day.change = "读数回落，可能已重置" }
                    else {
                        let delta = NSDecimalNumber(decimal: point.amount - last.amount).stringValue
                        day.change = "较上次记录 +\(delta) \(point.unit)"
                        day.from = last.time
                        day.connected = days.last?.point != nil
                    }
                }
                previous = point
            }
            days.append(day)
        }
        return days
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
        let schema: Int
        var accounts: [String: [TrafficPoint]]
    }
    private let file = VaultFile(name: "billing-traffic.vault", keyName: "billing.traffic.v1", limit: 1024 * 1024)
    private var failed = Set<String>()
    private func read() throws -> Archive {
        guard let data = try file.read() else { return Archive(schema: 1, accounts: [:]) }
        let archive = try ModelCoding.decode(Archive.self, data)
        guard archive.schema == 1 else { throw AppError.storage }
        for (owner, points) in archive.accounts {
            guard !owner.isEmpty, owner.count <= 128, points.count <= 30, points.allSatisfy({ $0.valid }),
                  zip(points, points.dropFirst()).allSatisfy({ $0.0.day < $0.1.day }) else { throw AppError.storage }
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
        let today = ShanghaiClock.day()
        guard let first = ShanghaiClock.addDays(-29, to: today) else { return nil }
        let window = first...today
        var archive = original
        archive.accounts = original.accounts.filter { owners.contains($0.key) }
            .mapValues { $0.filter { window.contains($0.day) } }.filter { !$0.value.isEmpty }
        let before = owner.flatMap { archive.accounts[$0] } ?? []
        if let owner, let new, window.contains(new.day) { archive.accounts[owner] = new.merging(into: before) }
        if archive.accounts != original.accounts {
            do {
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
