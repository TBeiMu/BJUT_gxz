import SwiftUI

struct BillingPage: View {
    @Environment(AppState.self) var app
    @State private var showingTraffic = false
    private var trafficOwner: String? { app.accountError == nil ? app.accounts.defaultAccount?.trafficID : nil }
    @State private var choosingDevice = false
    @State private var device: OnlineDevice?
    private var queryAllowed: Bool { app.network.ready && app.network.wifiAvailable && app.accounts.defaultAccount != nil && app.accountError == nil && !app.billingBusy && (app.billingCaptcha == nil || !app.billingCode.trimmed.isEmpty) }
    var body: some View {
        @Bindable var app = app
        let usedFraction = app.billing?.usedTrafficFraction
        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                Text("资费").font(.system(.largeTitle, design: .rounded, weight: .bold)).padding(.top, 15)
                HStack(alignment: .top, spacing: 12) {
                    Menu { ForEach(app.accounts.accounts) { account in Button(account.title) { Task { await app.setDefault(account.id) } } } } label: { HStack(spacing: 4) { Text(app.accounts.defaultAccount?.title ?? "未设置默认账号").lineLimit(2); Image(systemName: "chevron.down").font(.caption2) }.font(.subheadline).foregroundStyle(.primary) }.frame(maxWidth: .infinity, alignment: .leading)
                    ZStack(alignment: .topTrailing) {
                        HStack(alignment: .top, spacing: 4) { Color.clear.frame(width: 20, height: 20); ZStack(alignment: .topLeading) { ForEach(["刷新未确认，显示网页数据", "登录未确认，请重查或使用内置网页登录", "注销未确认，请刷新核对", "账号不符，请重新登录", "验证码未通过，请重填"], id: \.self) { Text($0).font(.subheadline).fixedSize(horizontal: false, vertical: true) } } }.frame(maxWidth: 180, alignment: .trailing).hidden().accessibilityHidden(true)
                        HStack(alignment: .top, spacing: 4) { if app.billingBusy { BrandLoader(size: 20) }; BillingStatusText(owner: trafficOwner).font(.subheadline).fixedSize(horizontal: false, vertical: true).multilineTextAlignment(.leading) }.frame(maxWidth: 180, alignment: .trailing)
                    }
                }.frame(minHeight: 48, alignment: .top)
                if let error = app.accountError { StorageNotice(module: "accounts", text: error) }
                LazyVGrid(columns: [GridItem(.flexible(), alignment: .top), GridItem(.flexible(), alignment: .top)], spacing: 12) {
                    ForEach(["可用流量", "已用流量", "消费保护", "账户余额"], id: \.self) { key in
                        let metric = app.billing?.metric(key) ?? BillingMetric(key: key, value: "未获取")
                        let showsTraffic = key == "已用流量" || key == "可用流量"
                        let card = AppCard {
                            VStack(alignment: .leading, spacing: 12) {
                                HStack(spacing: 4) {
                                    Text(key).font(.subheadline).foregroundStyle(.secondary)
                                    if showsTraffic {
                                        Spacer(minLength: 0)
                                        TrafficWaterIcon(usedFraction: usedFraction, available: key == "可用流量")
                                            .id(trafficOwner)
                                    }
                                }
                                ZStack(alignment: .leading) {
                                    Text("未获取").font(.title2.bold()).hidden().accessibilityHidden(true)
                                    Text(metric.value).font(.system(.title2, design: .rounded, weight: .bold)).lineLimit(2).minimumScaleFactor(0.65)
                                }.frame(minHeight: 44, alignment: .leading)
                                Text(metric.unit.isEmpty ? " " : metric.unit).font(.caption).foregroundStyle(.secondary)
                            }
                        }
                        if showsTraffic {
                            Button { showingTraffic = true } label: { card.contentShape(Rectangle()) }
                                .buttonStyle(.plain).disabled(trafficOwner == nil)
                                .accessibilityLabel("\(key) \(metric.value) \(metric.unit)，查看流量趋势")
                        } else { card }
                    }
                }
                if let data = app.billingCaptcha, let image = UIImage(data: data) { AppCard { HStack { TextField("验证码", text: $app.billingCode).textInputAutocapitalization(.never).autocorrectionDisabled().submitLabel(.done).onSubmit { if queryAllowed { app.refreshBilling() } }; Image(uiImage: image).resizable().scaledToFit().frame(width: 110, height: 46) } } }
                HStack { Button(app.billing == nil ? "登录查询" : "刷新资费") { app.refreshBilling() }.buttonStyle(.borderedProminent).disabled(!queryAllowed); Button("管理账号") { app.open(.campus, accountsFocus: true) }.buttonStyle(.bordered); Spacer(minLength: 0) }
                if !app.billingStatus.isEmpty && app.billingCanOffline == false && app.accounts.defaultAccount != nil {
                    Button("使用内置网页登录") { app.refreshBilling(web: true) }.disabled(!app.network.wifiAvailable || app.billingBusy || app.accountError != nil).font(.subheadline)
                }
                if let snapshot = app.billing {
                    Text((app.billingCached ? "历史缓存 · " : "最近成功查询 · ") + ShanghaiClock.format(snapshot.queriedAt, "M 月 d 日 HH:mm")).font(.caption).foregroundStyle(.secondary)
                    HStack { Text("在线设备").font(.headline); Spacer(); Button("注销设备") { if snapshot.devices.count == 1 { device = snapshot.devices[0] } else { choosingDevice = true } }.buttonStyle(.bordered).disabled(!app.billingCanOffline || snapshot.devices.isEmpty || app.billingBusy || !app.network.wifiAvailable) }
                    if let error = snapshot.deviceError { Text(error).font(.subheadline).foregroundStyle(.secondary) }
                    else if snapshot.devices.isEmpty { Text("无在线设备").font(.subheadline).foregroundStyle(.secondary) }
                    ForEach(snapshot.devices) { device in AppCard { VStack(alignment: .leading, spacing: 8) { Text(device.address.isEmpty ? "在线设备" : device.address).font(.headline); if !device.mac.isEmpty { Text(device.mac).font(.caption).foregroundStyle(.secondary) }; Text("登录时间：" + (device.loginTime.isEmpty ? "未获取" : device.loginTime)).font(.subheadline); Text("在线时长：" + (device.duration.isEmpty ? "未获取" : device.duration)).font(.subheadline); Text("使用流量：" + device.traffic).font(.subheadline) } } }
                }
            }.padding(.horizontal, 22).padding(.bottom, 20).frame(maxWidth: 760)
        }.navigationBarHidden(true)
            .sheet(isPresented: $showingTraffic) {
                if let owner = trafficOwner { TrafficSheet(owner: owner).id(owner) }
            }
            .onChange(of: trafficOwner) { _, _ in showingTraffic = false }
            .onChange(of: showingTraffic) { _, value in app.modal("traffic", value) }
            .onChange(of: choosingDevice || device != nil) { _, value in app.modal("device-offline", value) }
            .onDisappear { app.modal("device-offline", false); app.modal("traffic", false) }
            .onAppear { app.runAutomatic() }
            .confirmationDialog("选择要注销的设备", isPresented: $choosingDevice, titleVisibility: .visible) { ForEach(app.billing?.devices ?? []) { item in Button(item.address.isEmpty ? item.mac : item.address) { device = item } } }
            .confirmationDialog("确认注销这台在线设备？", isPresented: Binding(get: { device != nil }, set: { if !$0 { device = nil } }), titleVisibility: .visible, presenting: device) { selected in Button("确认注销设备", role: .destructive) { Task { await app.offlineDevice(selected) }; device = nil } } message: { _ in Text("这会使选中的设备下线。注销后不会自动重新认证。") }
    }
}


private struct TrafficWaterIcon: View {
    @Environment(AppState.self) private var app
    @Environment(\.colorScheme) private var scheme
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    let usedFraction: Double?
    let available: Bool

    var body: some View {
        let color = available ? app.appearance.availableTrafficColor(in: scheme) : app.appearance.accent
        ZStack {
            Circle().fill(color.opacity(0.07))
            if let usedFraction {
                let level = CGFloat(available ? 1 - usedFraction : usedFraction)
                ZStack {
                    TrafficWave(level: level, rear: true).fill(color.opacity(0.38))
                    TrafficWave(level: level, rear: false).fill(color)
                }
                .scaleEffect(x: available ? -1 : 1, y: 1)
                .clipShape(Circle())
                .animation(reduceMotion ? nil : .timingCurve(0.2, 0, 0, 1, duration: 0.44), value: level)
            } else {
                Capsule().fill(color).frame(width: 7.4, height: 1.4)
            }
            Circle().stroke(color, lineWidth: 1.29)
        }
        .frame(width: 14.4, height: 14.4)
        .frame(width: 18, height: 18)
        .accessibilityHidden(true)
    }
}

private struct TrafficWave: Shape {
    var level: CGFloat
    let rear: Bool
    var animatableData: CGFloat {
        get { level }
        set { level = newValue }
    }

    func path(in rect: CGRect) -> Path {
        guard level > 0 else { return Path() }
        guard level < 1 else { return Path(rect) }
        let unit = rect.width / 19.2
        let surface = rect.maxY - level * rect.height
        let amplitude = min(1, level * 6, (1 - level) * 6)
        func point(_ x: CGFloat, _ y: CGFloat) -> CGPoint {
            CGPoint(x: rect.midX + (x - 12) * unit, y: surface + y * unit * amplitude)
        }
        var path = Path()
        if rear {
            path.move(to: point(0, -1))
            path.addQuadCurve(to: point(11, -1), control: point(6, -4))
            path.addQuadCurve(to: point(24, -3), control: point(16, 2))
        } else {
            path.move(to: point(0, 0.6))
            path.addCurve(to: point(12, 0.1), control1: point(5.2, 2.6), control2: point(8.3, 2.95))
            path.addCurve(to: point(24, -1.1), control1: point(15.7, -2.75), control2: point(19, -2.2))
        }
        path.addLine(to: CGPoint(x: rect.maxX, y: rect.maxY + 3))
        path.addLine(to: CGPoint(x: rect.minX, y: rect.maxY + 3))
        path.closeSubpath()
        return path
    }
}

private struct BillingStatusText: View {
    @Environment(AppState.self) private var app
    @State private var expired: ContinuousClock.Instant?
    let owner: String?

    var body: some View {
        let deadline = app.billingResultDeadline
        let result = app.billingStatus == "查询成功" || app.billingStatus == "查询失败"
        let ready = deadline.map { expired == $0 || ContinuousClock.now >= $0 } ?? false
        Group {
            if let owner, !app.billingBusy, app.billingCaptcha == nil, app.billingPage == nil,
               app.billingStatus.isEmpty || (result && ready) {
                if let history = app.trafficHistory, history.owner == owner, history.warning == nil, !history.points.isEmpty {
                    TimelineView(.everyMinute) { _ in
                        Text(TrafficForecast.estimate(history.points, now: Date()).summary)
                    }
                } else { Text(result ? "暂无预测" : "") }
            } else { Text(app.billingStatus) }
        }.task(id: deadline) {
            guard let deadline else { return }
            do { try await ContinuousClock().sleep(until: deadline) } catch { return }
            if app.billingResultDeadline == deadline { expired = deadline }
        }
    }
}
