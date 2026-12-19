import SwiftUI
import Observation
import PhotosUI
import CoreImage
import CoreImage.CIFilterBuiltins
import ImageIO
import UniformTypeIdentifiers

struct AppearancePreferences: Codable, Equatable {
    var theme = "system"
    var accent = 0
    var preset = 0
    var mode = "preset"
    var blur = 12.0
    var transparency = 4.0
    var photoColor: [Double] = [0.6, 0.8, 0.9]
    // Optional stored fields let older appearance files decode without losing their photo or colours.
    var liquidGlass: Bool?
    var glassTransparency: Double?
    var liquidGlassEnabled: Bool {
        get { liquidGlass ?? false }
        set { liquidGlass = newValue }
    }
    var activeTransparency: Double {
        get { liquidGlassEnabled ? (glassTransparency ?? 58) : transparency }
        set { if liquidGlassEnabled { glassTransparency = newValue } else { transparency = newValue } }
    }
    var valid: Bool {
        ["system", "light", "dark"].contains(theme) && (0..<4).contains(accent) && (0..<6).contains(preset) &&
        ["preset", "photo", "color"].contains(mode) && (0...24).contains(blur) && (0...100).contains(transparency) &&
        (0...100).contains(glassTransparency ?? 58) && photoColor.count == 3 && photoColor.allSatisfy { (0...1).contains($0) }
    }
}

private struct PreparedWallpaper: @unchecked Sendable {
    let image: UIImage
    let jpegData: Data
    let averageColor: [Double]
}

private enum WallpaperPreparationError: Error {
    case invalidImage
    case encodingFailed
}

@MainActor @Observable final class AppearanceStore {
    @ObservationIgnored private var editingTransparency = false
    @ObservationIgnored private var photoImportID: UUID?
    @ObservationIgnored private var photoImportTask: Task<Void, Never>?
    var preferences = AppearancePreferences() { didSet { if !editingTransparency { persistPreferences() } } }
    var photo: UIImage?
    var error: String?
    static var photoURL: URL { VaultFile.directory.appendingPathComponent("wallpaper.jpg") }
    static let accents: [Color] = [Color(hex: 0xE5482E), Color(hex: 0x276BC0), Color(hex: 0x207B58), Color(hex: 0x7050B5)]
    static let titles = ["蓝青", "薄荷", "薰衣草", "樱粉", "暖杏", "灰白"]
    static let gradients: [[Color]] = [[Color(hex: 0xF1F4F7), Color(hex: 0xF8F8F7), Color(hex: 0xFBFAF8)], [Color(hex: 0xE8F2EE), Color(hex: 0xF0F5F2), Color(hex: 0xF4F6F4)], [Color(hex: 0xEEEBF6), Color(hex: 0xF3F2F8), Color(hex: 0xF5F4F8)], [Color(hex: 0xF6EBEF), Color(hex: 0xF8F2F3), Color(hex: 0xF7F4F4)], [Color(hex: 0xF6EEE4), Color(hex: 0xF8F4EE), Color(hex: 0xF7F5F1)], [Color(hex: 0xEDEEEF), Color(hex: 0xF3F3F3), Color(hex: 0xF5F5F4)]]
    static let swatches: [[Color]] = [[Color(hex: 0xA9CDF4), Color(hex: 0xD0EAF0), Color(hex: 0xE5E8FA)], [Color(hex: 0xA8DCCB), Color(hex: 0xD3EDE2), Color(hex: 0xE6F0ED)], [Color(hex: 0xC8B7E7), Color(hex: 0xE4DAF2), Color(hex: 0xE8E7F5)], [Color(hex: 0xE8B9CF), Color(hex: 0xF4DFE7), Color(hex: 0xF0E8F1)], [Color(hex: 0xE8C29E), Color(hex: 0xF3E2CD), Color(hex: 0xF5EBDF)], [Color(hex: 0xC5CFD8), Color(hex: 0xE2E7EB), Color(hex: 0xF0F2F5)]]
    init() {
        if let bytes = UserDefaults.standard.data(forKey: "appearance.preferences"), let value = try? JSONDecoder().decode(AppearancePreferences.self, from: bytes), value.valid { preferences = value }
        if let data = try? Data(contentsOf: Self.photoURL), data.count <= 20 * 1024 * 1024 { photo = UIImage(data: data) }
        if photo == nil && preferences.mode != "preset" { preferences.mode = "preset" }
    }
    var accent: Color {
        if preferences.liquidGlassEnabled && preferences.theme == "system" {
            let day = UIColor(Self.accents[preferences.accent])
            let night = UIColor(accentColor(dark: true))
            return Color(uiColor: UIColor { traits in traits.userInterfaceStyle == .dark ? night : day })
        }
        return accentColor(dark: preferences.theme == "dark")
    }
    private func accentColor(dark: Bool) -> Color {
        if dark { return [Color(hex: 0xFF6E52), Color(hex: 0x83B8FF), Color(hex: 0x72D0AB), Color(hex: 0xB8A2FF)][preferences.accent] }
        return Self.accents[preferences.accent]
    }
    var colorScheme: ColorScheme? { preferences.theme == "system" ? nil : preferences.theme == "dark" ? .dark : .light }
    var colors: [Color] {
        if preferences.mode == "color" { let v = preferences.photoColor, base = Color(red: v[0], green: v[1], blue: v[2]), paper = schemeColor; return [base.mixed(with: paper, fraction: 0.78), base.mixed(with: paper, fraction: 0.9), base.mixed(with: paper, fraction: 0.96)] }
        if preferences.theme == "dark" { return Self.swatches[preferences.preset].map { $0.mixed(with: Color(hex: 0x0F1115), fraction: 0.9) } }
        return Self.gradients[preferences.preset]
    }
    private var schemeColor: Color { preferences.theme == "dark" ? Color(hex: 0x0F1115) : Color(hex: 0xF5F5F5) }
    private func persistPreferences() {
        guard preferences.valid, let data = try? JSONEncoder().encode(preferences) else { return }
        UserDefaults.standard.set(data, forKey: "appearance.preferences")
    }
    func setTransparencyEditing(_ editing: Bool) {
        guard editingTransparency != editing else { return }
        editingTransparency = editing
        if !editing { persistPreferences() }
    }
    func cancelPhotoImport() {
        photoImportID = nil
        photoImportTask?.cancel()
        photoImportTask = nil
    }
    func selectPhoto(_ item: PhotosPickerItem?) {
        cancelPhotoImport()
        guard let item else { return }
        let requestID = UUID()
        photoImportID = requestID
        error = nil
        photoImportTask = Task { [weak self] in
            guard let self else { return }
            defer {
                if self.photoImportID == requestID {
                    self.photoImportTask = nil
                    self.photoImportID = nil
                }
            }
            guard let data = try? await item.loadTransferable(type: Data.self),
                  self.photoImportID == requestID, !Task.isCancelled else { return }
            await self.importPhoto(data, requestID: requestID)
        }
    }
    private func importPhoto(_ data: Data, requestID: UUID) async {
        guard photoImportID == requestID, !Task.isCancelled else { return }
        let worker = Task.detached(priority: .userInitiated) {
            try Self.preparePhoto(data)
        }
        let prepared: PreparedWallpaper
        do {
            prepared = try await withTaskCancellationHandler {
                try await worker.value
            } onCancel: {
                worker.cancel()
            }
        } catch is CancellationError {
            return
        } catch WallpaperPreparationError.invalidImage {
            guard photoImportID == requestID, !Task.isCancelled else { return }
            self.error = "图片无法读取或文件过大"
            return
        } catch WallpaperPreparationError.encodingFailed {
            guard photoImportID == requestID, !Task.isCancelled else { return }
            self.error = "图片保存失败"
            return
        } catch {
            guard photoImportID == requestID, !Task.isCancelled else { return }
            self.error = "图片保存失败"
            return
        }
        guard photoImportID == requestID, !Task.isCancelled else { return }
        do {
            try VaultFile.atomicWrite(prepared.jpegData, to: Self.photoURL)
            photo = prepared.image
            var updated = preferences
            updated.photoColor = prepared.averageColor
            updated.mode = "photo"
            preferences = updated
        } catch {
            guard photoImportID == requestID, !Task.isCancelled else { return }
            self.error = "图片未能保存，原背景已保留"
        }
    }
    nonisolated private static func preparePhoto(_ data: Data) throws -> PreparedWallpaper {
        guard data.count <= 30 * 1024 * 1024,
              let source = CGImageSourceCreateWithData(data as CFData, nil),
              let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
              let width = (properties[kCGImagePropertyPixelWidth] as? NSNumber)?.intValue,
              let height = (properties[kCGImagePropertyPixelHeight] as? NSNumber)?.intValue,
              width > 0, height > 0, width <= 60_000_000 / height else {
            throw WallpaperPreparationError.invalidImage
        }
        try Task.checkCancellation()
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceThumbnailMaxPixelSize: 2400,
            kCGImageSourceCreateThumbnailWithTransform: true
        ]
        guard let thumbnail = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary) else {
            throw WallpaperPreparationError.invalidImage
        }
        try Task.checkCancellation()
        let encoded = NSMutableData()
        guard let destination = CGImageDestinationCreateWithData(encoded, UTType.jpeg.identifier as CFString, 1, nil) else {
            throw WallpaperPreparationError.encodingFailed
        }
        CGImageDestinationAddImage(destination, thumbnail, [kCGImageDestinationLossyCompressionQuality: 0.88] as CFDictionary)
        guard CGImageDestinationFinalize(destination) else { throw WallpaperPreparationError.encodingFailed }
        try Task.checkCancellation()

        let input = CIImage(cgImage: thumbnail)
        let filter = CIFilter.areaAverage()
        filter.inputImage = input
        filter.extent = input.extent
        guard let output = filter.outputImage else { throw WallpaperPreparationError.encodingFailed }
        var pixel = [UInt8](repeating: 0, count: 4)
        CIContext(options: [.workingColorSpace: NSNull()]).render(output, toBitmap: &pixel, rowBytes: 4,
            bounds: CGRect(x: 0, y: 0, width: 1, height: 1), format: .RGBA8, colorSpace: CGColorSpaceCreateDeviceRGB())
        try Task.checkCancellation()
        return PreparedWallpaper(image: UIImage(cgImage: thumbnail), jpegData: encoded as Data,
            averageColor: pixel.prefix(3).map { Double($0) / 255 })
    }
    func reset() {
        var defaults = AppearancePreferences()
        defaults.blur = preferences.blur
        defaults.photoColor = preferences.photoColor
        preferences = defaults
    }
}
extension Color {
    init(hex: UInt32) { self.init(red: Double((hex >> 16) & 255) / 255, green: Double((hex >> 8) & 255) / 255, blue: Double(hex & 255) / 255) }
    func mixed(with other: Color, fraction: Double) -> Color { Color(uiColor: UIColor(self).mixed(with: UIColor(other), fraction: fraction)) }
}
private extension UIColor {
    func mixed(with other: UIColor, fraction: Double) -> UIColor {
        var a = (CGFloat(0), CGFloat(0), CGFloat(0), CGFloat(0)), b = a
        guard getRed(&a.0, green: &a.1, blue: &a.2, alpha: &a.3), other.getRed(&b.0, green: &b.1, blue: &b.2, alpha: &b.3) else { return other }
        let t = CGFloat(fraction)
        return UIColor(red: a.0 * (1 - t) + b.0 * t, green: a.1 * (1 - t) + b.1 * t, blue: a.2 * (1 - t) + b.2 * t, alpha: a.3 * (1 - t) + b.3 * t)
    }
}
private struct GlassLight: View {
    static let titles = ["冰蓝留白","薄荷微光","白桃雾","柔彩渐变","深海蓝","午夜靛蓝"]
    private static let day: [[UInt32]] = [
        [0xFFFFFF, 0xBBDCF8, 0xCCE6FF],
        [0xF4FFFC, 0xBAECDC, 0xD6F5E7],
        [0xFFFCFA, 0xFFCFD8, 0xFFE5DB],
        [0xFBF8FF, 0xDECFFF, 0xFFD7E6],
        [0xC3D9F1, 0xE9F5FF, 0xB5D6F5],
        [0xDBE1FF, 0xBFC6ED, 0xC9D6FF]
    ]
    private static let night: [[UInt32]] = [
        [0x152B40, 0x264563, 0x213D5F],
        [0x0D2024, 0x144B45, 0x163B38],
        [0x281C27, 0x522E40, 0x412832],
        [0x211C36, 0x3F3560, 0x512A43],
        [0x071427, 0x123B60, 0x092645],
        [0x1C2859, 0x080B21, 0x101336]
    ]
    let preferences: AppearancePreferences
    let dark: Bool
    private var colors: [Color] {
        let base = Color(hex: dark ? 0x101523 : 0xF1F6FC)
        if preferences.mode == "color" {
            let rgb = preferences.photoColor
            let color = Color(red: rgb[0], green: rgb[1], blue: rgb[2])
            return Array(repeating: base.mixed(with: color, fraction: dark ? 0.23 : 0.34), count: 3)
        }
        return (dark ? Self.night : Self.day)[preferences.preset].map { Color(hex: $0) }
    }
    var body: some View {
        let light = colors
        Canvas { context, size in
            let w = size.width, h = size.height, span = max(w, h * 0.62)
            let bounds = Path(CGRect(origin: .zero, size: size))
            context.fill(bounds, with: .color(dark ? Color(hex: 0x090F1D) : Color(hex: 0xF5F6F8)))
            func pool(_ color: Color, _ x: CGFloat, _ y: CGFloat, _ radius: CGFloat) {
                context.fill(bounds, with: .radialGradient(Gradient(colors: [color, color.opacity(0)]),
                    center: CGPoint(x: w*x, y: h*y), startRadius: 0, endRadius: span*radius))
            }
            guard w > 0, h > 0 else { return }
            if preferences.mode == "preset" {
                context.fill(bounds, with: .color(light[0]))
                context.scaleBy(x: w / h, y: 1)
                let square = Path(CGRect(x: 0, y: 0, width: h, height: h))
                func glow(_ color: Color, _ x: CGFloat, _ y: CGFloat, _ radius: CGFloat) {
                    context.fill(square, with: .radialGradient(Gradient(colors: [color, color.opacity(0)]),
                        center: CGPoint(x: h*x, y: h*y), startRadius: 0, endRadius: h*radius))
                }
                switch preferences.preset {
                case 0, 5:
                    context.fill(square, with: .radialGradient(Gradient(colors: [light[0], light[0], light[2], light[1]]),
                        center: CGPoint(x: h*0.5, y: h*0.46), startRadius: 0, endRadius: h*0.72))
                case 1:
                    glow(light[1], 0.05, 0.02, 1.05)
                    glow(light[2], 0.95, 1, 0.82)
                case 2:
                    glow(light[2], 0.82, 1, 0.92)
                    glow(light[1], 0, 0.93, 1.05)
                case 3:
                    glow(light[1], 0, 0.08, 0.88)
                    glow(light[2], 1, 0.86, 0.95)
                default:
                    context.fill(square, with: .linearGradient(Gradient(colors: [light[0], light[2], light[1]]),
                        startPoint: .zero, endPoint: CGPoint(x: 0, y: h)))
                }
                return
            }
            pool(light[0], 0.08, 0.17, 0.86)
            pool(light[2], 0.94, 0.46, 0.64)
            pool(light[1], 0.10, 0.82, 0.78)
            pool(light[0], 0.94, 1, 0.72)
            context.scaleBy(x: w / h, y: 1)
            func arc(_ x: CGFloat, _ y: CGFloat, _ radius: CGFloat, _ color: Color, _ gain: Double) {
                let glow = Color.white.opacity((dark ? 0.20 : 0.72) * gain)
                let shade = dark ? color : color.mixed(with: Color(hex: 0x38609A), fraction: 0.28)
                let band = Gradient(stops: [.init(color: .clear, location: 0.63),
                    .init(color: shade.opacity(0.42 * gain), location: 0.85),
                    .init(color: shade.opacity(0.82 * gain), location: 0.90),
                    .init(color: glow, location: 0.914), .init(color: glow.opacity(0.46), location: 0.94),
                    .init(color: .clear, location: 1)])
                context.fill(Path(CGRect(x: 0, y: 0, width: h, height: h)), with: .radialGradient(band,
                    center: CGPoint(x: h * x, y: h * y), startRadius: 0, endRadius: h * radius))
            }
            arc(-0.14, -0.35, 1.06, light[0], 1)
            arc(1.12, 1.44, 1.02, light[2], 0.85)
        }
    }
}

struct AppBackground: View {
    @Environment(AppState.self) var app
    @Environment(\.colorScheme) var scheme
    @Environment(\.accessibilityReduceMotion) var reduceMotion
    var body: some View {
        let preferences = app.appearance.preferences
        GeometryReader { geometry in
            ZStack {
                Color(scheme == .dark ? .black : .white)
                if preferences.mode == "photo", let photo = app.appearance.photo {
                    Image(uiImage: photo).resizable().scaledToFill().frame(width: geometry.size.width, height: geometry.size.height).blur(radius: preferences.blur).clipped()
                    if scheme == .dark { Color.black.opacity(preferences.liquidGlassEnabled ? 0.74 : 0.68) }
                    else { Color.white.opacity(preferences.liquidGlassEnabled ? 0.68 : 0.35) }
                } else if preferences.liquidGlassEnabled {
                    GlassLight(preferences: preferences, dark: scheme == .dark)
                        .id(preferences.preset)
                        .transition(.opacity)
                        .animation(reduceMotion ? nil : .easeInOut(duration: 0.5), value: preferences.preset)
                } else {
                    LinearGradient(colors: app.appearance.colors, startPoint: .topLeading, endPoint: .bottomTrailing)
                    if scheme == .dark { Color.black.opacity(0.68) } else { Color.white.opacity(0.35) }
                }
            }.animation(reduceMotion ? nil : .easeInOut(duration: 0.28), value: preferences.liquidGlassEnabled)
        }.ignoresSafeArea()
    }
}

private func glassRim(dark: Bool) -> LinearGradient {
    LinearGradient(stops: [
        .init(color: .white.opacity(dark ? 0.68 : 1), location: 0),
        .init(color: Color(hex: 0xE5FBFF).opacity(dark ? 0.38 : 0.96), location: 0.18),
        .init(color: .white.opacity(dark ? 0.09 : 0.48), location: 0.39),
        .init(color: Color(hex: 0x7191BA).opacity(dark ? 0.26 : 0.29), location: 0.58),
        .init(color: .white.opacity(dark ? 0.20 : 0.76), location: 0.82),
        .init(color: .white.opacity(dark ? 0.55 : 1), location: 1)
    ], startPoint: .topLeading, endPoint: .bottomTrailing)
}

struct CourseGlass {
    private static let paper: [UInt32] = [0xD8E6F5, 0xE4DCF4, 0xD8EDE1, 0xF5DED8, 0xF2E8CC, 0xD7EBED]
    private static let day: [UInt32] = [0x86B6EF, 0xB89CE8, 0x72CCA2, 0xF29E9B, 0xEDB972, 0x6BCCD2]
    private static let night: [UInt32] = [0x345875, 0x58437B, 0x295F50, 0x773F46, 0x715130, 0x235966]
    let index: Int
    let past: Bool
    var paperColor: Color { Color(hex: Self.paper[index]) }
    init(index: Int, past: Bool = false) {
        self.index = index % Self.paper.count
        self.past = past
    }
    init(_ course: Course, last: Int, now: Date) {
        let index = course.name.unicodeScalars.reduce(0) { ($0 + Int($1.value)) % Self.paper.count }
        let today = ShanghaiClock.day(now)
        let ended = LessonTimes.end(last).map { ShanghaiClock.format(now, "HH:mm") >= $0 } ?? false
        self.init(index: index, past: course.date < today || (course.date == today && ended))
    }
    func color(dark: Bool) -> Color {
        let hue = Color(hex: (dark ? Self.night : Self.day)[index])
        return past ? hue.mixed(with: Color(hex: dark ? 0x303640 : 0xE2E7ED), fraction: 0.68) : hue
    }
    func opacity(dark: Bool) -> Double { past ? 0.54 : (dark ? 0.72 : 0.66) }
    func gradient(dark: Bool) -> Gradient {
        let tint = color(dark: dark), alpha = opacity(dark: dark)
        return Gradient(stops: [
            .init(color: tint.mixed(with: .white, fraction: dark ? 0.10 : 0.34).opacity(alpha), location: 0),
            .init(color: tint.opacity(alpha * 0.86), location: 0.43),
            .init(color: tint.opacity(alpha + 0.14), location: 1)
        ])
    }
}

struct GlassSurface<S: InsettableShape>: View {
    @Environment(AppState.self) private var app
    @Environment(\.colorScheme) private var scheme
    @Environment(\.accessibilityReduceTransparency) private var reduceTransparency
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.colorSchemeContrast) private var contrast
    let shape: S
    var dock = false
    var course: CourseGlass? = nil
    var compact = false
    private var dark: Bool { scheme == .dark }
    private var sheen: LinearGradient {
        LinearGradient(stops: [.init(color: .white.opacity(dark ? 0.13 : 0.42), location: 0),
            .init(color: Color(hex: 0xDAF5FF).opacity(dark ? 0.024 : 0.075), location: 0.28),
            .init(color: .clear, location: 0.53), .init(color: .clear, location: 0.75),
            .init(color: .white.opacity(dark ? 0.065 : 0.24), location: 1)],
            startPoint: .topLeading, endPoint: .bottom)
    }
    private var bevel: LinearGradient {
        LinearGradient(stops: [.init(color: .white.opacity(dark ? 0.20 : 0.5), location: 0),
            .init(color: .clear, location: 0.24), .init(color: .clear, location: 0.68),
            .init(color: Color(hex: 0x23375E).opacity(dark ? 0.23 : 0.10), location: 1)],
            startPoint: .top, endPoint: .bottom)
    }
    @ViewBuilder private var material: some View {
        #if compiler(>=6.2)
        if #available(iOS 26.0, *) {
            Color.clear.glassEffect(.clear, in: shape)
        } else { shape.fill(.ultraThinMaterial) }
        #else
        shape.fill(.ultraThinMaterial)
        #endif
    }
    var body: some View {
        let preferences = app.appearance.preferences
        let tint = dark ? Color(hex: 0x20232B) : Color.white
        let opacity = course?.opacity(dark: dark) ?? (dock ? 0.48 : 1 - preferences.activeTransparency / 100)
        let alpha = reduceTransparency ? 1 : (contrast == .increased ? max(0.8, opacity) : opacity)
        let strength = min(1, alpha * 4, (1 - alpha) * 5)
        ZStack {
            if preferences.liquidGlassEnabled {
                if alpha > 0 {
                    if alpha < 1 { material.opacity(min(1, alpha * 4)) }
                    Group {
                        if let course, !reduceTransparency, contrast != .increased {
                            shape.fill(LinearGradient(gradient: course.gradient(dark: dark), startPoint: .topLeading, endPoint: .bottomTrailing))
                            shape.fill(LinearGradient(stops: [.init(color: .clear, location: 0.84),
                                .init(color: .white.opacity(dark ? 0.10 : 0.24), location: 0.97), .init(color: .clear, location: 1)],
                                startPoint: .top, endPoint: .bottom))
                        } else {
                            shape.fill((course?.color(dark: dark) ?? tint).opacity(alpha))
                        }
                    }
                    .shadow(color: .black.opacity((dark ? 0.20 : 0.10) * min(1, alpha * 4)),
                            radius: compact ? 2 : (dock ? 10 : 6), y: compact ? 1 : (dock ? 4 : 2))
                    shape.fill(sheen).opacity(strength)
                    shape.strokeBorder(bevel, lineWidth: compact ? 1.6 : 2.5).opacity(strength)
                }
                shape.strokeBorder(glassRim(dark: dark), lineWidth: compact ? 0.7 : (dock ? 1 : 0.9))
            } else if dock {
                shape.fill(.white)
                shape.strokeBorder(.black.opacity(0.06), lineWidth: 0.5)
            } else {
                shape.fill(tint.opacity(opacity))
                shape.strokeBorder(dark ? Color.white.opacity(0.14) : Color.black.opacity(0.08), lineWidth: 0.6)
            }
        }
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.28), value: preferences.liquidGlassEnabled)
        .allowsHitTesting(false).accessibilityHidden(true)
    }
}

private struct GlassPress: ButtonStyle {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.colorScheme) private var scheme
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .overlay {
                RadialGradient(colors: [.white.opacity(scheme == .dark ? 0.12 : 0.34), .clear],
                               center: .center, startRadius: 0, endRadius: 100)
                    .clipShape(RoundedRectangle(cornerRadius: 22))
                    .opacity(configuration.isPressed ? 1 : 0)
                    .allowsHitTesting(false).accessibilityHidden(true)
            }
            .scaleEffect(!reduceMotion && configuration.isPressed ? 0.974 : 1)
            .animation(reduceMotion ? nil : configuration.isPressed ? .easeOut(duration: 0.075) :
                .spring(duration: 0.32, bounce: 0.17), value: configuration.isPressed)
    }
}

extension View {
    @ViewBuilder func glassPress(_ enabled: Bool, dock: Bool = false) -> some View {
        if enabled { buttonStyle(GlassPress()) }
        else if dock { buttonStyle(.automatic) }
        else { buttonStyle(.plain) }
    }
}

struct AppCard<Content: View>: View {
    @Environment(AppState.self) var app
    @ViewBuilder var content: Content
    var body: some View {
        content.padding(16).frame(maxWidth: .infinity, alignment: .leading)
            .background { GlassSurface(shape: RoundedRectangle(cornerRadius: app.appearance.preferences.liquidGlassEnabled ? 22 : 14)) }
    }
}

// Draw only sample geometry. The wallpaper, surfaces and selected tab use the same
// views as the app and never read a student's schedule, exams or grades.
private struct GlassPreview: View {
    @Environment(AppState.self) private var app
    @Environment(\.colorScheme) private var scheme
    private var accent: Color { app.appearance.accent }
    private var summary: String {
        let p = app.appearance.preferences
        let theme = p.theme == "system" ? "跟随系统" : (p.theme == "dark" ? "深色" : "浅色")
        let name = ["朱红", "晴空蓝", "松绿", "暮紫"][p.accent]
        let background = p.mode == "preset" ? GlassLight.titles[p.preset] : (p.mode == "photo" ? "自选图片" : "图片主色")
        return "\(theme) · \(name) · \(background)"
    }
    var body: some View {
        GeometryReader { geometry in
            let u = min(geometry.size.width / 320, geometry.size.height / 176)
            VStack(spacing: 10 * u) {
                HStack(spacing: 12 * u) {
                    timetable.frame(width: 156 * u, height: 108 * u)
                    VStack(spacing: 10 * u) {
                        tile("checklist", line: 37, unit: u)
                        tile("chart.bar", line: 50, unit: u)
                    }
                }
                HStack(spacing: 0) {
                    ForEach(AppTab.allCases, id: \.self) { tab in
                        Image(systemName: tab.symbol).font(.system(size: 12 * u, weight: .medium))
                            .foregroundStyle(tab == .schedule ? Color.primary : Color.secondary)
                            .frame(maxWidth: .infinity).offset(y: -u)
                    }
                }
                .frame(width: 150 * u, height: 30 * u)
                .background { DockLens(position: 0, count: AppTab.allCases.count, accent: accent) }
                .background { GlassSurface(shape: Capsule(), dock: true) }
            }
            .frame(width: geometry.size.width, height: geometry.size.height)
            .background { AppBackground() }
        }
        .aspectRatio(320.0 / 176.0, contentMode: .fit).frame(maxHeight: 176)
        .clipShape(RoundedRectangle(cornerRadius: 18))
        .overlay(RoundedRectangle(cornerRadius: 18).strokeBorder(.primary.opacity(0.08), lineWidth: 0.7))
        .allowsHitTesting(false).accessibilityElement(children: .ignore)
        .accessibilityLabel("液态玻璃效果示例，含课表、信息卡片和底栏")
        HStack(spacing: 7) {
            Circle().fill(accent).frame(width: 7, height: 7)
            Text(summary).font(.caption).foregroundStyle(.secondary)
        }
    }
    private var timetable: some View {
        let ink = scheme == .dark ? Color.white : Color.black
        let mark = accent
        let dark = scheme == .dark
        return Canvas { context, size in
            let cell = size.width / 8, line = size.height / 6
            for day in 0..<7 {
                let x = (CGFloat(day) + 1) * cell
                let r = cell * (day == 2 ? 0.23 : 0.12)
                context.fill(Path(ellipseIn: CGRect(x: x - r, y: line - r, width: r * 2, height: r * 2)),
                             with: .color(day == 2 ? mark : ink.opacity(0.36)))
                for row in 0..<3 {
                    let occupied = day % 3 == row
                    let y = (1.8 + CGFloat(row) * 1.13) * line
                    let rect = CGRect(x: x - 0.41 * cell, y: y, width: cell * 0.82, height: line)
                    let tile = Path(roundedRect: rect, cornerRadius: cell * 0.24)
                    if occupied {
                        context.fill(tile, with: .linearGradient(CourseGlass(index: day).gradient(dark: dark), startPoint: rect.origin,
                            endPoint: CGPoint(x: rect.maxX, y: rect.maxY)))
                        context.stroke(tile, with: .color(.white.opacity(dark ? 0.38 : 0.85)), lineWidth: line * 0.055)
                        let dash = CGRect(x: x - 0.19 * cell, y: y + line * 0.28, width: cell * 0.38, height: line * 0.11)
                        context.fill(Path(roundedRect: dash, cornerRadius: line * 0.06), with: .color(ink.opacity(0.55)))
                    } else { context.fill(tile, with: .color(ink.opacity(0.055))) }
                }
            }
        }
    }
    private func tile(_ icon: String, line: CGFloat, unit u: CGFloat) -> some View {
        HStack(spacing: 9 * u) {
            Image(systemName: icon).font(.system(size: 13 * u)).foregroundStyle(accent)
                .frame(width: 27 * u, height: 27 * u).background(accent.opacity(0.12), in: Circle())
            VStack(alignment: .leading, spacing: 6 * u) {
                Capsule().fill(.primary).frame(width: line * u, height: 5 * u)
                Capsule().fill(.secondary).frame(width: 62 * u, height: 3 * u)
            }
        }
        .frame(width: 120 * u, height: 49 * u)
        .background { GlassSurface(shape: RoundedRectangle(cornerRadius: 15 * u)) }
    }
}

private struct GlassChoices<Value: Hashable>: View {
    @Environment(\.colorScheme) private var scheme
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.accessibilityReduceTransparency) private var reduceTransparency
    @Environment(\.colorSchemeContrast) private var contrast
    @Environment(\.dynamicTypeSize) private var typeSize
    @Binding var selection: Value
    let options: [(Value, String)]

    var body: some View {
        ViewThatFits(in: .horizontal) {
            if !typeSize.isAccessibilitySize {
                HStack(spacing: 4) { choices(horizontal: true) }
            }
            VStack(spacing: 4) { choices(horizontal: false) }
        }
        .padding(4).background(.primary.opacity(0.06), in: RoundedRectangle(cornerRadius: 18))
        .animation(reduceMotion ? nil : .easeOut(duration: 0.16), value: selection)
    }

    private func choices(horizontal: Bool) -> some View {
        ForEach(options.indices, id: \.self) { index in
            let (value, title) = options[index]
            let chosen = selection == value
            Button { selection = value } label: {
                ZStack {
                    Text(title).fontWeight(.semibold).hidden().accessibilityHidden(true)
                    Text(title).fontWeight(chosen ? .semibold : .regular)
                }
                .font(.footnote).multilineTextAlignment(.center).fixedSize(horizontal: horizontal, vertical: true)
                .padding(.horizontal, 3).frame(maxWidth: .infinity, minHeight: 44)
                .background { if chosen { highlight } }.contentShape(Rectangle())
            }
            .buttonStyle(.plain).accessibilityAddTraits(chosen ? .isSelected : [])
        }
    }

    @ViewBuilder private var highlight: some View {
        let dark = scheme == .dark
        let shape = RoundedRectangle(cornerRadius: 14)
        if reduceTransparency || contrast == .increased {
            shape.fill(Color(uiColor: .secondarySystemBackground)).overlay(shape.strokeBorder(.primary, lineWidth: 1))
        } else {
            shape.fill(LinearGradient(colors: [.white.opacity(dark ? 0.21 : 0.86), .white.opacity(dark ? 0.06 : 0.4),
                .white.opacity(dark ? 0.12 : 0.66)], startPoint: .top, endPoint: .bottom))
                .background(.tint.opacity(0.09), in: shape)
                .overlay(shape.strokeBorder(glassRim(dark: dark), lineWidth: 0.8))
        }
    }
}

struct AppearancePage: View {
    @Environment(AppState.self) var app
    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(\.colorScheme) private var scheme
    @Environment(\.scenePhase) private var scenePhase
    @State private var photoItem: PhotosPickerItem?
    @State private var photoPicker = false
    @State private var appearanceTab: AppTab?
    var body: some View {
        @Bindable var appearance = app.appearance
        ScrollView {
            VStack(spacing: 16) {
                AppCard {
                    VStack(alignment: .leading, spacing: 14) {
                        Label("效果预览", systemImage: "sparkles").font(.headline)
                        if appearance.preferences.liquidGlassEnabled {
                            GlassPreview()
                        } else {
                            HStack { Image("Bird").resizable().scaledToFit().frame(width: 42, height: 42); VStack(alignment: .leading) { Text("工小助").font(.headline); Text("让校园生活轻松一点").font(.subheadline).foregroundStyle(.secondary) }; Spacer(); Image(systemName: "chevron.right") }
                            Text("文字和图标始终清晰显示").font(.caption).foregroundStyle(.secondary)
                        }
                    }
                }
                AppCard {
                    Toggle(isOn: $appearance.preferences.liquidGlassEnabled) {
                        Label {
                            VStack(alignment: .leading, spacing: 4) {
                                Text("液态玻璃").font(.headline)
                                Text(appearance.preferences.liquidGlassEnabled ? "卡片通透度 \(Int(appearance.preferences.activeTransparency))%" : "卡片与底栏透出背景色")
                                    .font(.caption).foregroundStyle(.secondary)
                            }
                        } icon: {
                            if appearance.preferences.liquidGlassEnabled {
                                Image(systemName: "sparkles").font(.title2).foregroundStyle(appearance.accent)
                                    .frame(width: 40, height: 40)
                                    .background(RadialGradient(colors: [appearance.accent.opacity(0.06), appearance.accent.opacity(0.32)],
                                        center: UnitPoint(x: 0.3, y: 0.225), startRadius: 0, endRadius: 34), in: Circle())
                                    .overlay(Circle().strokeBorder(glassRim(dark: scheme == .dark), lineWidth: 1))
                            } else {
                                Image(systemName: "sparkles").font(.title3).foregroundStyle(appearance.accent)
                                    .frame(width: 38, height: 38)
                                    .background(appearance.accent.opacity(0.12), in: RoundedRectangle(cornerRadius: 12))
                            }
                        }
                    }
                    .tint(appearance.accent)
                    .accessibilityIdentifier("liquid_glass_toggle")
                }
                AppCard {
                    VStack(alignment: .leading, spacing: 16) {
                        Text("主题").font(.headline)
                        if appearance.preferences.liquidGlassEnabled {
                            GlassChoices(selection: $appearance.preferences.theme, options: [("system", "跟随系统"), ("light", "浅色"), ("dark", "深色")])
                        } else {
                            Picker("主题", selection: $appearance.preferences.theme) { Text("跟随系统").tag("system"); Text("浅色").tag("light"); Text("深色").tag("dark") }.pickerStyle(.segmented)
                        }
                        Text("强调色").font(.headline)
                        HStack { ForEach(0..<4) { index in Button { appearance.preferences.accent = index } label: { Circle().fill(AppearanceStore.accents[index]).frame(width: 38, height: 38).overlay { if appearance.preferences.accent == index { Image(systemName: "checkmark").foregroundStyle(.white) } } }.accessibilityLabel(["朱红", "晴空蓝", "松绿", "暮紫"][index]); Spacer() } }
                    }
                }
                AppCard {
                    VStack(alignment: .leading, spacing: 14) {
                        Text("颜色背景").font(.headline)
                        LazyVGrid(columns: Array(repeating: GridItem(.flexible()), count: 3)) {
                            ForEach(0..<6) { index in
                                let current = appearance.preferences
                                let selected = current.mode == "preset" && current.preset == index
                                Button { appearance.preferences.preset = index; appearance.preferences.mode = "preset" } label: {
                                    Text(current.liquidGlassEnabled ? GlassLight.titles[index] : AppearanceStore.titles[index]).font(.subheadline).frame(maxWidth: .infinity).padding(.vertical, 20)
                                        .background {
                                            if current.liquidGlassEnabled {
                                                GlassLight(preferences: AppearancePreferences(preset: index), dark: scheme == .dark)
                                            } else {
                                                LinearGradient(colors: AppearanceStore.gradients[index] + [AppearanceStore.swatches[index][2]],
                                                               startPoint: .topLeading, endPoint: .bottomTrailing)
                                            }
                                        }
                                        .clipShape(RoundedRectangle(cornerRadius: 12))
                                        .foregroundStyle(current.liquidGlassEnabled && scheme == .dark ? .white : Color(hex: 0x1B1D22))
                                        .overlay(RoundedRectangle(cornerRadius: 12).strokeBorder(selected ? appearance.accent : .clear, lineWidth: 2))
                                }
                            }
                        }
                        Button { appearance.cancelPhotoImport(); photoItem = nil; photoPicker = true } label: { Label("选择图片", systemImage: "photo") }.buttonStyle(.bordered)
                        if appearance.photo != nil {
                            if appearance.preferences.liquidGlassEnabled {
                                GlassChoices(selection: $appearance.preferences.mode, options: [("photo", "自选图片"), ("color", "图片主色"), ("preset", "颜色背景")])
                            } else {
                                Picker("图片显示", selection: $appearance.preferences.mode) { Text("自选图片").tag("photo"); Text("图片主色").tag("color"); Text("颜色背景").tag("preset") }.pickerStyle(.segmented)
                            }
                            Text("图片模糊 \(Int(appearance.preferences.blur))").font(.subheadline)
                            Slider(value: $appearance.preferences.blur, in: 0...24, step: 1)
                        }
                    }
                }
                AppCard {
                    VStack(alignment: .leading, spacing: 14) {
                        Text("卡片通透度 \(Int(appearance.preferences.activeTransparency))%").font(.headline)
                        Slider(value: $appearance.preferences.activeTransparency, in: 0...100, step: 2,
                               onEditingChanged: { appearance.setTransparencyEditing($0) })
                        if appearance.preferences.liquidGlassEnabled {
                            GlassChoices(selection: $appearance.preferences.activeTransparency,
                                         options: [(20, "轻透 20%"), (58, "默认 58%"), (100, "全透 100%")])
                        } else {
                            let layout = typeSize.isAccessibilitySize ? AnyLayout(VStackLayout(alignment: .leading)) : AnyLayout(HStackLayout())
                            layout {
                                ForEach([4, 20, 100], id: \.self) { value in
                                    let title = value == 100 ? "全透" : (value == 20 ? "轻透" : "默认")
                                    Button("\(title) \(value)%") { appearance.preferences.activeTransparency = Double(value) }
                                        .buttonStyle(.bordered)
                                }
                            }
                        }
                    }
                }
                AppCard { VStack(alignment: .leading, spacing: 12) { Text("推荐搭配").font(.headline); Button("薄荷 · 松绿 · 轻透") { appearance.preferences.preset = 1; appearance.preferences.accent = 2; appearance.preferences.mode = "preset"; appearance.preferences.activeTransparency = 20 }; Button("恢复默认外观") { appearance.reset() } } }
            }.padding(20).frame(maxWidth: 760)
        }.navigationTitle("个性化")
            .photosPicker(isPresented: $photoPicker, selection: $photoItem, matching: .images)
            .onAppear { appearanceTab = app.tab }
            .onChange(of: photoPicker || appearance.error != nil) { _, value in app.modal("photo-picker", value) }.onDisappear {
                app.modal("photo-picker", false)
                appearance.setTransparencyEditing(false)
                appearanceTab = nil
                appearance.cancelPhotoImport()
            }
            .onChange(of: photoItem) { _, item in
                if appearanceTab == nil || appearanceTab != app.tab || scenePhase == .background { appearance.cancelPhotoImport() }
                else { appearance.selectPhoto(item) }
            }
            .onChange(of: app.tab) { _, tab in
                if appearanceTab != tab { appearance.cancelPhotoImport() }
            }
            .onChange(of: scenePhase) { _, phase in
                if phase == .background { appearance.cancelPhotoImport() }
            }
            .alert("图片未保存", isPresented: Binding(get: { appearance.error != nil }, set: { if !$0 { appearance.error = nil } })) { Button("知道了") { appearance.error = nil } } message: { Text(appearance.error ?? "") }
    }
}
