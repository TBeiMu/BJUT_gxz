import SwiftUI

@main struct GongXiaoZhuApp: App {
    @State private var state = AppState()
    var body: some Scene { WindowGroup { RootView().environment(state).tint(state.appearance.accent).preferredColorScheme(state.appearance.colorScheme) } }
}

struct RootView: View {
    @Environment(AppState.self) var app
    @Environment(\.scenePhase) var scenePhase
    @Environment(\.accessibilityReduceMotion) var reduceMotion
    @State private var splash = true
    var body: some View {
        @Bindable var app = app
        ZStack {
            AppBackground()
            ZStack {
                ForEach(AppTab.allCases, id: \.self) { tab in
                    NavigationStack(path: Binding(get: { app.paths[tab] ?? [] }, set: { app.paths[tab] = $0 })) {
                        Group {
                            switch tab { case .schedule: ScheduleHome(); case .billing: BillingPage(); case .mine: MinePage() }
                        }.frame(maxWidth: .infinity, maxHeight: .infinity).background { AppBackground() }.navigationDestination(for: AppPage.self) { page in
                            Group {
                                switch page {
                                case .campus: CampusPage()
                                case .schedule: ScheduleManagementPage()
                                case .shuttle: ShuttlePage()
                                case .appearance: AppearancePage()
                                case .exams: ExamsPage()
                                case .grades: GradesPage()
                                case .update: UpdatePage()
                                case .about: AboutPage()
                                }
                            }.frame(maxWidth: .infinity, maxHeight: .infinity).background { AppBackground() }.toolbar(.visible, for: .navigationBar).toolbarBackground(.hidden, for: .navigationBar)
                        }.toolbarBackground(.hidden, for: .navigationBar)
                    }.background(.clear).opacity(app.tab == tab ? 1 : 0).allowsHitTesting(app.tab == tab).accessibilityHidden(app.tab != tab)
                }
            }
            if splash {
                Color(hex: 0xF7F8FA).ignoresSafeArea()
                VStack(spacing: 22) { BrandLoader(size: 100, motion: .week); Text("工小助").font(.system(size: 28, weight: .semibold)); Text("让校园生活轻松一点").font(.subheadline).foregroundStyle(.secondary) }.foregroundStyle(Color(hex: 0x1B1D22))
            }
            if scenePhase != .active { Color(hex: 0xF7F8FA).ignoresSafeArea(); Image("LaunchMark").resizable().scaledToFit().frame(width: 90, height: 90) }
        }
        .background { PrivacyCurtain().frame(width: 0, height: 0) }
        .safeAreaInset(edge: .bottom, spacing: 0) {
            VStack(spacing: 8) {
                if let receipt = app.undo, !app.hasModal {
                    HStack { Text(receipt.message).font(.subheadline); Spacer(); Button("撤销") { Task { await app.performUndo() } }.fontWeight(.semibold) }.padding(14).background(.regularMaterial, in: RoundedRectangle(cornerRadius: 14)).padding(.horizontal, 20).task(id: receipt.id) { await app.activateUndo() }
                }
                dock.padding(.horizontal, 32).padding(.bottom, 5)
            }.opacity(splash ? 0 : 1)
        }
        .task { await app.start(); try? await Task.sleep(for: .milliseconds(reduceMotion ? 200 : 1600)); withAnimation(.easeOut(duration: 0.25)) { splash = false } }
        .onChange(of: scenePhase) { _, phase in
            if phase == .active { app.sceneBecameActive() }
            else if phase == .background { app.background() }
        }
        .onChange(of: app.hasModal) { _, presented in if !presented { Task { await app.activateUndo() } } }
        .sheet(item: $app.accountEdit) { edit in AccountEditor(edit: edit).environment(app) }
        .sheet(item: $app.courseEdit) { context in CourseEditor(context: context).environment(app) }
        .sheet(item: $app.examEdit) { edit in ExamEditor(edit: edit).environment(app) }
        .sheet(item: $app.academicTarget, onDismiss: { if !app.academicCommitting { app.cancelAcademic() } }) { target in AcademicLoginSheet(target: target).environment(app) }
        .sheet(item: $app.schedulePage, onDismiss: { if !app.scheduleSubmitting { app.pauseImport() } }) { page in SchoolPageSheet(page: page).environment(app) }
        .sheet(item: $app.billingPage, onDismiss: { if app.billingPrefill != nil { Task { await app.stopBilling() } } }) { page in SchoolPageSheet(page: page).environment(app) }
        .alert("工小助", isPresented: Binding(get: { app.message != nil }, set: { if !$0 { app.message = nil } })) { Button("知道了") { app.message = nil } } message: { Text(app.message ?? "") }
        .alert("发现 iOS 新版本", isPresented: Binding(get: { app.updates.offered != nil && !app.hasModal && app.message == nil && scenePhase == .active }, set: { if !$0 { app.updates.offered = nil } }), presenting: app.updates.offered) { next in
            Button("取消更新", role: .cancel) { app.updates.offered = nil }
            Button("忽略本次更新") { app.updates.ignore(next) }
            Button("立即更新") { app.updates.select(next); app.open(.update) }
        } message: { next in Text("\(next.versionName)\n\(next.releaseNotes)\n未签名，签名与安装自行处理") }
    }

    private var dock: some View {
        let liquid = app.appearance.preferences.liquidGlassEnabled
        return HStack(spacing: 0) {
            ForEach(AppTab.allCases, id: \.self) { tab in
                let chosen = app.tab == tab
                Button { app.tab = tab; app.runAutomatic() } label: {
                    VStack(spacing: 4) {
                        Image(systemName: tab.symbol).font(.system(size: 20, weight: chosen ? .semibold : .regular))
                        Text(tab.title).font(.caption)
                        Circle().fill(chosen && !liquid ? Color(hex: 0xE5482E) : .clear).frame(width: 4, height: 4)
                    }
                    .foregroundStyle(liquid ? (chosen ? Color.primary : Color.secondary) : (chosen ? Color(hex: 0x1B1D22) : .gray))
                    .frame(maxWidth: .infinity, minHeight: 58).contentShape(Rectangle())
                }
                .glassPress(liquid, dock: true)
                .accessibilityAddTraits(chosen ? .isSelected : [])
            }
        }
        .background {
            if liquid {
                let index = AppTab.allCases.firstIndex(of: app.tab) ?? 0
                DockLens(position: CGFloat(index), count: AppTab.allCases.count, accent: app.appearance.accent)
                    .animation(reduceMotion ? nil : .spring(duration: 0.4, bounce: 0.12), value: index)
                    .allowsHitTesting(false).accessibilityHidden(true)
            }
        }
        .background { GlassSurface(shape: Capsule(), dock: true) }
    }
}

struct DockLens: View, Animatable {
    @Environment(\.colorScheme) private var scheme
    var position: CGFloat
    let count: Int
    let accent: Color
    var animatableData: CGFloat {
        get { position }
        set { position = newValue }
    }
    var body: some View {
        GeometryReader { geometry in
            let dark = scheme == .dark
            let slot = geometry.size.width / CGFloat(count)
            let unit = min(1, geometry.size.height / 58)
            let x = min(max(position, 0), CGFloat(count - 1))
            let stretch = abs(sin(.pi * x))
            let width = min(slot * (1 + 0.28 * stretch), slot * (1 + 2 * min(x, CGFloat(count - 1) - x))) - 8 * unit
            let center = (x + 0.5) * slot
            Capsule()
                .fill(LinearGradient(colors: [.white.opacity(dark ? 0.25 : 0.94), .white.opacity(dark ? 0.08 : 0.40),
                                               .white.opacity(dark ? 0.16 : 0.80)], startPoint: .top, endPoint: .bottom))
                .background(accent.opacity(dark ? 0.09 : 0.095), in: Capsule())
                .overlay(Capsule().strokeBorder(LinearGradient(colors: [.white.opacity(dark ? 0.52 : 1),
                    .white.opacity(0.12), .white.opacity(dark ? 0.32 : 0.95)], startPoint: .topLeading, endPoint: .bottomTrailing), lineWidth: unit))
                .frame(width: max(0, width), height: max(0, geometry.size.height - (8 + 3 * stretch) * unit))
                .position(x: center, y: geometry.size.height / 2)
            let diameter = max(3, 4 * unit)
            Circle().fill(accent).frame(width: diameter, height: diameter).position(x: center, y: geometry.size.height - 9 * unit)
        }
    }
}

struct EmptyCard: View {
    let title: String
    var detail = ""
    var symbol = "tray"
    var body: some View { AppCard { VStack(alignment: .leading, spacing: 12) { Image(systemName: symbol).font(.title).foregroundStyle(.secondary); Text(title).font(.headline); if !detail.isEmpty { Text(detail).font(.subheadline).foregroundStyle(.secondary) } }.padding(.vertical, 16) } }
}
struct StorageNotice: View {
    @Environment(AppState.self) var app
    let module: String
    let text: String
    @State private var confirm = false
    var body: some View {
        AppCard { VStack(alignment: .leading, spacing: 12) { Text(text).font(.subheadline); Button("重新读取") { Task { do { switch module { case "accounts": app.accounts = try await app.accountStore.load(); app.accountError = nil; case "schedule": app.schedule = try await app.scheduleStore.load(); app.scheduleError = nil; default: app.academic = try await app.academicStore.load(); app.academicError = nil } } catch { app.notify(error) } } }; Button("清除本模块资料并重新开始", role: .destructive) { confirm = true } } }
            .onChange(of: confirm) { _, value in app.modal("storage-reset-" + module, value) }.onDisappear { app.modal("storage-reset-" + module, false) }
            .confirmationDialog("清除后无法恢复本模块资料，确定继续？", isPresented: $confirm, titleVisibility: .visible) { Button("清除本模块资料", role: .destructive) { Task { await app.resetStorage(module) } } }
    }
}
