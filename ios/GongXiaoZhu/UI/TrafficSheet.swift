import SwiftUI

struct TrafficSheet: View {
    @Environment(AppState.self) private var app
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var phase
    @State private var hourly = true
    @State private var now = Date()
    let owner: String

    private var history: TrafficHistory? {
        guard app.accountError == nil, app.accounts.defaultAccount?.trafficID == owner,
              app.trafficHistory?.owner == owner else { return nil }
        return app.trafficHistory
    }
    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                HStack {
                    Text("流量趋势").font(.title2.bold()).accessibilityAddTraits(.isHeader)
                    Spacer()
                    Button { dismiss() } label: {
                        Image(systemName: "xmark").font(.body.weight(.medium)).foregroundStyle(.secondary)
                            .frame(width: 32, height: 32).background(.secondary.opacity(0.10), in: Circle())
                            .frame(width: 44, height: 44)
                    }.accessibilityLabel("关闭")
                }
                Picker("日期范围", selection: $hourly) {
                    Text("近 24 小时").tag(true)
                    Text("近 30 天").tag(false)
                }.pickerStyle(.segmented)
                if let history {
                    let days = TrafficDay.window(history.points, ending: now, hourly: hourly)
                    let units = Set(days.compactMap { $0.point?.unit }).sorted()
                    let first = ShanghaiClock.calendar.date(byAdding: .day, value: -29, to: ShanghaiClock.calendar.startOfDay(for: now)) ?? now
                    let hasData = history.points.contains { $0.at >= first && $0.at <= now }
                    if let warning = history.warning { Text(warning).foregroundStyle(.red) }
                    if !units.isEmpty {
                        TrafficReadings(days: days, units: units, hourly: hourly, now: now, accent: app.appearance.accent)
                            .id(hourly)
                    } else if history.warning == nil {
                        VStack(spacing: 12) {
                            Image(systemName: "chart.xyaxis.line").font(.title2).foregroundStyle(app.appearance.accent)
                            Text(hasData ? "近 24 小时无记录" : "暂无流量记录").font(.headline)
                            Text(hasData ? "可切换到近 30 天查看" : "成功查询资费后，这里会记录流量变化")
                                .font(.subheadline).foregroundStyle(.secondary)
                        }.frame(maxWidth: .infinity).padding(.vertical, 40).multilineTextAlignment(.center)
                    }
                    if history.warning == nil && hasData {
                        forecastCard(TrafficForecast.estimate(history.points, now: now))
                    }
                } else { ProgressView("正在读取本机记录…") }
            }.padding(22).frame(maxWidth: 680)
        }
        .presentationDetents([.height(650), .large]).presentationCornerRadius(30).presentationDragIndicator(.visible)
        .onChange(of: hourly) { _, _ in now = Date() }
        .onChange(of: history?.points.last?.at) { _, _ in now = Date() }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.significantTimeChangeNotification)) { _ in now = Date() }
        .task(id: phase) {
            guard phase == .active else { return }
            now = Date()
            await app.loadTraffic()
            // Move the local window only while visible. Never poll the school service.
            while !Task.isCancelled {
                let seconds = 60 - Date().timeIntervalSince1970.truncatingRemainder(dividingBy: 60)
                do { try await Task.sleep(for: .seconds(seconds)) } catch { return }
                now = Date()
            }
        }
    }
    private func forecastCard(_ forecast: TrafficForecast) -> some View {
        let color: Color = forecast.enough.map { $0 ? Color.green : Color.orange } ?? .secondary
        let opacity = app.appearance.preferences.liquidGlassEnabled ? 0.16 : 0.10
        return VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 6) {
                Image(systemName: "sparkles").foregroundStyle(color)
                Text("月底预测").font(.subheadline.bold())
                Spacer()
                Text("每月 1 日重置").font(.footnote).foregroundStyle(.secondary)
            }
            Text(forecast.title).font(.title3.bold())
            if let budget = forecast.dailyBudget {
                Text(budget).font(.headline) + Text("  含查询当天").font(.footnote).foregroundColor(.secondary)
            }
            Text(forecast.detail).font(.subheadline).foregroundStyle(.secondary)
        }.padding(16).background(LinearGradient(colors: [color.opacity(opacity), color.opacity(0.045)],
            startPoint: .topLeading, endPoint: .bottomTrailing), in: RoundedRectangle(cornerRadius: 18))
    }
}

private struct TrafficReadings: View {
    let days: [TrafficDay]
    let units: [String]
    let hourly: Bool
    let now: Date
    let accent: Color
    @State private var picked: String?
    var body: some View {
        let selected = days.firstIndex { $0.id == picked } ?? days.lastIndex { $0.point != nil } ?? 0
        let row = days[selected]
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 4) {
                VStack(alignment: .leading, spacing: 2) {
                    if let p = row.point {
                        Text("已用流量  ·  " + p.time).font(.subheadline).foregroundStyle(.secondary)
                        (Text(p.value).font(.system(.largeTitle, design: .rounded, weight: .bold)) +
                            Text(" " + p.unit).font(.title3.bold()).foregroundColor(.secondary))
                            .monospacedDigit().minimumScaleFactor(0.65)
                    } else {
                        Text(row.date).font(.subheadline).foregroundStyle(.secondary)
                        Text("当天无记录").font(.title2.bold()).frame(minHeight: 42)
                    }
                }.frame(maxWidth: .infinity, alignment: .leading)
                .accessibilityElement(children: .ignore).accessibilityLabel(row.spoken)
                .accessibilityAdjustableAction { direction in
                    if direction == .increment && selected + 1 < days.count { picked = days[selected + 1].id }
                    if direction == .decrement && selected > 0 { picked = days[selected - 1].id }
                }
                stepButton(selected - 1, backwards: true)
                stepButton(selected + 1, backwards: false)
            }
            Text(hint(row)).font(.footnote).foregroundStyle(.secondary).accessibilityHidden(true)
            ForEach(units, id: \.self) { unit in
                if units.count > 1 { Text(unit).font(.subheadline.bold()) }
                TrafficPlot(days: days, selected: selected, unit: unit, hourly: hourly, now: now, accent: accent) {
                    picked = days[$0].id
                }
            }
        }
    }
    private func stepButton(_ index: Int, backwards: Bool) -> some View {
        Button { if days.indices.contains(index) { picked = days[index].id } } label: {
            Image(systemName: backwards ? "chevron.left" : "chevron.right").font(.body.weight(.medium))
                .frame(width: 38, height: 38).background(.secondary.opacity(0.09), in: Circle()).frame(width: 44, height: 44)
        }.tint(.primary).disabled(!days.indices.contains(index))
            .accessibilityLabel(backwards ? (hourly ? "上一条" : "前一天") : (hourly ? "下一条" : "后一天"))
    }
    private func hint(_ row: TrafficDay) -> String {
        if let change = row.change, let from = row.from {
            return "相比 " + from + "  " + change.replacingOccurrences(of: "较上次记录 ", with: "")
        }
        if let change = row.change { return change }
        if row.point == nil { return "选择有记录的日期查看读数" }
        return hourly && days.count == 1 ? "再次查询后可查看变化" : "所选范围内的第一条记录"
    }
}

private struct TrafficPlot: View {
    @Environment(\.dynamicTypeSize) private var typeSize
    let days: [TrafficDay]
    let selected: Int
    let unit: String
    let hourly: Bool
    let now: Date
    let accent: Color
    let pick: (Int) -> Void
    private var zoom: Bool { hourly && days.count > 1 }
    private var start: Date { zoom ? days[0].point!.at : now.addingTimeInterval(-TrafficPoint.dayLength) }
    private var end: Date { zoom ? days[days.count - 1].point!.at : now }
    private var labels: [String] {
        if !hourly { return [days[0].date, days[15].date, days[29].date] }
        if !zoom { return ["24 小时前", "12 小时前", "现在"] }
        let span = end.timeIntervalSince(start)
        return [start, start.addingTimeInterval(span / 2), end].map { ShanghaiClock.format($0, span < 120 ? "HH:mm:ss" : "HH:mm") }
    }
    var body: some View {
        let values: [Decimal?] = days.map { $0.point?.unit == unit ? $0.point?.amount : nil }
        let data = values.compactMap { $0 }
        let low = data.min() ?? 0
        let high = data.max() ?? 0
        let height: CGFloat = low == high ? 82 : 158
        let ticks = labels
        let positions: [CGFloat] = days.indices.map { i in
            if !hourly { return CGFloat(i) / 29 }
            return CGFloat(days[i].point!.at.timeIntervalSince(start) / end.timeIntervalSince(start))
        }
        VStack(spacing: 4) {
            HStack(spacing: 0) {
                if low != high && !typeSize.isAccessibilitySize {
                    let top = NSDecimalNumber(decimal: high).stringValue
                    let bottom = NSDecimalNumber(decimal: low).stringValue
                    if max(top.count, bottom.count) <= 9 {
                        VStack(alignment: .leading) { Text(top); Spacer(); Text(bottom) }
                            .font(.caption2).foregroundStyle(.secondary).padding(.vertical, 4).frame(height: height)
                    }
                }
                GeometryReader { proxy in
                    Canvas { context, size in
                        draw(&context, size: size, values: values, positions: positions, low: low, high: high)
                    }.contentShape(Rectangle())
                    .onTapGesture { location in select(location.x, width: proxy.size.width, positions: positions) }
                    .simultaneousGesture(DragGesture(minimumDistance: 8).onChanged { gesture in
                        if abs(gesture.translation.width) > abs(gesture.translation.height) {
                            select(gesture.location.x, width: proxy.size.width, positions: positions)
                        }
                    })
                }.frame(height: height)
            }
            HStack {
                Text(ticks[0]); Spacer()
                if !typeSize.isAccessibilitySize { Text(ticks[1]); Spacer() }
                Text(ticks[2])
            }.font(.footnote).foregroundStyle(.secondary)
        }.accessibilityHidden(true)
    }
    private func select(_ x: CGFloat, width: CGFloat, positions: [CGFloat]) {
        let ratio = min(1, max(0, (x - 12) / max(1, width - 24)))
        if !hourly { pick(Int((ratio * 29).rounded())); return }
        let indices = days.indices.filter { days[$0].point?.unit == unit }
        if let i = indices.min(by: { abs(positions[$0] - ratio) < abs(positions[$1] - ratio) }) { pick(i) }
    }
    private func draw(_ context: inout GraphicsContext, size: CGSize, values: [Decimal?], positions: [CGFloat], low: Decimal, high: Decimal) {
        let base = size.height - 12
        func center(_ i: Int, _ value: Decimal) -> CGPoint {
            let ratio = low == high ? 0.5 : NSDecimalNumber(decimal: (value - low) / (high - low)).doubleValue
            return CGPoint(x: 12 + max(1, size.width - 24) * positions[i], y: 12 + (base - 12) * CGFloat(1 - ratio))
        }
        func circle(_ pt: CGPoint, _ radius: CGFloat) -> Path {
            Path(ellipseIn: CGRect(x: pt.x - radius, y: pt.y - radius, width: radius * 2, height: radius * 2))
        }
        let levels: [CGFloat] = low == high ? [size.height / 2] : [12, size.height / 2, base]
        for y in levels {
            var grid = Path()
            grid.move(to: CGPoint(x: 12, y: y)); grid.addLine(to: CGPoint(x: size.width - 12, y: y))
            context.stroke(grid, with: .color(.secondary.opacity(0.22)), style: StrokeStyle(lineWidth: 1, dash: [4, 4]))
        }
        let fill = Gradient(colors: [accent.opacity(0.24), accent.opacity(0)])
        for i in values.indices {
            guard let value = values[i] else { continue }
            let pt = center(i, value)
            if days[i].connected, i > 0, let last = values[i-1] {
                let prev = center(i-1, last)
                var area = Path()
                area.move(to: CGPoint(x: prev.x, y: base)); area.addLine(to: prev); area.addLine(to: pt)
                area.addLine(to: CGPoint(x: pt.x, y: base)); area.closeSubpath()
                context.fill(area, with: .linearGradient(fill, startPoint: .zero, endPoint: CGPoint(x: 0, y: base)))
                var line = Path(); line.move(to: prev); line.addLine(to: pt)
                context.stroke(line, with: .color(accent), lineWidth: 2.6)
            }
            context.fill(circle(pt, 3), with: .color(accent))
        }
        if let value = values[selected] {
            let pt = center(selected, value)
            var marker = Path(); marker.move(to: pt); marker.addLine(to: CGPoint(x: pt.x, y: base))
            context.stroke(marker, with: .color(accent.opacity(0.45)), lineWidth: 1)
            context.fill(circle(pt, 11), with: .color(accent.opacity(0.17)))
            context.fill(circle(pt, 6), with: .color(accent))
            context.fill(circle(pt, 3), with: .color(Color(uiColor: .systemBackground)))
        }
    }
}
