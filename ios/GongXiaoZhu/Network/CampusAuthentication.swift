import Foundation

struct CampusResult: Sendable {
    var message: String
    var mode: NetworkMode?
    var completed = false
    var needsChoice = false
}

/// One monotonic deadline for the complete campus login work phase and its cleanup.
/// The work phase includes initial detection, credential submission and final
/// connectivity confirmation.  Cleanup is allowed to finish only until the
/// absolute end of the following eight second window.
struct CampusAuthenticationDeadline: Sendable {
    static let workSeconds: Double = 15
    static let cleanupSeconds: Double = 8
    let workEnd: ContinuousClock.Instant
    let cleanupEnd: ContinuousClock.Instant

    init(now: ContinuousClock.Instant = ContinuousClock.now) {
        workEnd = now.advanced(by: .seconds(Self.workSeconds))
        cleanupEnd = workEnd.advanced(by: .seconds(Self.cleanupSeconds))
    }

    var workRemaining: Double { remaining(until: workEnd) }
    var hasWorkTime: Bool { workRemaining > 0 }

    func requestTimeout(default value: Double) throws -> Double {
        let remaining = workRemaining
        guard remaining > 0 else { throw AppError.campusTimeout }
        return min(value, remaining)
    }

    var cleanupDeadline: ContinuousClock.Instant { cleanupEnd }

    func remaining(until deadline: ContinuousClock.Instant) -> Double {
        let duration = ContinuousClock.now.duration(to: deadline).components
        return max(0, Double(duration.seconds) + Double(duration.attoseconds) / 1_000_000_000_000_000_000)
    }
}

private enum CampusProbe: Sendable {
    case status(NetworkMode, Bool), timedOut, unrecognized
    case internet(Bool)
}
private final class CampusConfirmation: @unchecked Sendable {
    private let lock = NSLock()
    private var result: CampusResult?
    private var recheckMode: NetworkMode?
    private var submissionPending = false
    var current: CampusResult? { lock.withLock { result } }
    var pendingRecheck: NetworkMode? { lock.withLock { recheckMode } }
    var hasPendingSubmission: Bool { lock.withLock { submissionPending } }
    func setRecheckMode(_ mode: NetworkMode?) { lock.withLock { recheckMode = mode } }
    func submissionStarted(_ mode: NetworkMode) { lock.withLock { recheckMode = mode; submissionPending = true } }
    func submissionAnswered() { lock.withLock { submissionPending = false; if recheckMode == .publicWifi { recheckMode = nil } } }
    func record(_ result: CampusResult, before deadline: CampusAuthenticationDeadline) -> Bool {
        lock.withLock {
            guard deadline.hasWorkTime, self.result == nil else { return false }
            self.result = result
            return true
        }
    }
}

enum CampusAuthentication {
    static let publicStatus = URL(string: "http://10.21.251.3/drcom/chkstatus")!
    static let dormStatus = URL(string: "http://10.21.221.98/drcom/chkstatus")!
    static func parse(_ text: String) throws -> Bool {
        var payload = text.trimmed.replacingOccurrences(of: "\u{feff}", with: "")
        if !payload.hasPrefix("{") {
            guard let matched = payload.captures("^[a-zA-Z_$][a-zA-Z0-9_$]*\\s*\\(([\\s\\S]*)\\)\\s*;?$").first else { throw AppError.response }
            payload = matched[1]
        }
        let root = try jsonObject(Data(payload.utf8))
        switch scalar(root["result"]) { case "1": return true; case "0": return false; default: throw AppError.response }
    }
    static func status(_ url: URL, transport: NetworkTransport, deadline: CampusAuthenticationDeadline? = nil) async throws -> Bool {
        let timeout = try deadline?.requestTimeout(default: 8) ?? 8
        let response = try await transport.request(Addresses.query(url, [("callback", "dr1002")]), purpose: .portal, timeout: timeout, limit: 128 * 1024, deadline: deadline?.workEnd)
        guard (200...299).contains(response.status) else { throw response.status >= 300 && response.status < 400 ? AppError.address : AppError.connection }
        return try parse(response.text())
    }
    private static let ipv4Addresses = ["https://connectivitycheck.platform.hicloud.com/generate_204", "https://connect.rom.miui.com/generate_204"]
    private static func ipv4Probe(_ address: String, transport: NetworkTransport, deadline: CampusAuthenticationDeadline? = nil) async -> Bool {
        do {
            let timeout = try deadline?.requestTimeout(default: 4) ?? 4
            let response = try await withDeadline(timeout, timeoutError: .campusTimeout) {
                try await transport.request(URL(string: address)!, purpose: .connectivity, timeout: timeout, limit: 4096, ipv4: true, deadline: deadline?.workEnd)
            }
            return response.status == 204
        } catch { return false }
    }
    private static func ipv4Internet(_ transport: NetworkTransport, deadline: CampusAuthenticationDeadline? = nil, onConfirmed: @escaping @Sendable () async -> Void) async {
        await withTaskGroup(of: Bool.self) { group in
            for address in ipv4Addresses {
                group.addTask { await ipv4Probe(address, transport: transport, deadline: deadline) }
            }
            defer { group.cancelAll() }
            for await online in group where online { await onConfirmed(); return }
        }
    }
    private static func authenticated(_ mode: NetworkMode, internet: Bool = false) -> CampusResult {
        CampusResult(message: internet ? "宿舍 WiFi 已联网（IPv4 已验证），无需重复登录" : (mode == .publicWifi ? "公共 WiFi 已认证，无需重复登录" : "宿舍 WiFi 已认证，无需重复登录"), mode: mode, completed: true)
    }
    private static func publish(_ result: CampusResult, deadline: CampusAuthenticationDeadline, confirmation: CampusConfirmation,
                                confirmed: @Sendable (CampusResult) async -> Void) async {
        guard deadline.hasWorkTime, !Task.isCancelled, confirmation.record(result, before: deadline) else { return }
        // Recheck immediately before invoking the UI callback: a response that
        // races the shared deadline must not surface as a late success.
        guard deadline.hasWorkTime, !Task.isCancelled else { return }
        await confirmed(result)
    }
    static func login(transport: NetworkTransport, mode: NetworkMode, deadline: CampusAuthenticationDeadline = CampusAuthenticationDeadline(),
                      credentials: @escaping @Sendable () async throws -> CampusAccount?,
                      progress: @escaping @Sendable (String) async -> Void, confirmed: @escaping @Sendable (CampusResult) async -> Void) async -> CampusResult {
        let confirmation = CampusConfirmation()
        var result: CampusResult
        do {
            guard deadline.hasWorkTime else { throw AppError.campusTimeout }
            await progress("正在检查校园认证状态…")
            if mode == .auto {
                var recognized: [NetworkMode] = []
                var timedOut = false
                let early = await withTaskGroup(of: CampusProbe.self, returning: CampusResult?.self) { group in
                    for probeMode in [NetworkMode.publicWifi, .dormWifi] {
                        group.addTask {
                            do {
                                let online = try await Self.status(probeMode == .publicWifi ? publicStatus : dormStatus, transport: transport, deadline: deadline)
                                return .status(probeMode, online)
                            } catch AppError.campusTimeout { return .timedOut }
                            catch { return .unrecognized }
                        }
                    }
                    defer { group.cancelAll() }
                    for await probe in group {
                        let result: CampusResult
                        switch probe {
                        case .status(let probeMode, let online):
                            if !online {
                                recognized.append(probeMode)
                                if probeMode == .dormWifi {
                                    for address in ipv4Addresses {
                                        group.addTask { .internet(await ipv4Probe(address, transport: transport, deadline: deadline)) }
                                    }
                                }
                                continue
                            }
                            result = authenticated(probeMode)
                        case .timedOut: timedOut = true; continue
                        case .unrecognized: continue
                        case .internet(true): result = authenticated(.dormWifi, internet: true)
                        case .internet(false): continue
                        }
                        await publish(result, deadline: deadline, confirmation: confirmation, confirmed: confirmed)
                        return result
                    }
                    return nil
                }
                if let early { result = early }
                else if recognized.count == 2 { result = CampusResult(message: "公共与宿舍认证端点均返回有效状态，请选择当前 WiFi 类型后手动登录", needsChoice: true) }
                else if let selected = recognized.first {
                    result = try await authenticate(transport, mode: selected, preflight: false, deadline: deadline,
                                                    credentials: credentials, progress: progress, confirmation: confirmation, confirmed: confirmed)
                } else if timedOut {
                    throw AppError.campusTimeout
                } else {
                    result = CampusResult(message: "未识别到校园认证服务，请确认校园 WiFi 或手动选择网络类型")
                }
            } else {
                result = try await authenticate(transport, mode: mode, preflight: nil, deadline: deadline, credentials: credentials,
                                                progress: progress, confirmation: confirmation, confirmed: confirmed)
            }
        } catch {
            result = CampusResult(message: safeMessage(error), mode: confirmation.pendingRecheck ?? (mode == .auto ? nil : mode))
        }
        if confirmation.current == nil, let recheckMode = confirmation.pendingRecheck, deadline.hasWorkTime, transport.lease.isValid && !Task.isCancelled {
            await progress("正在通过当前 WiFi 复核校园联网状态…")
            do {
                if recheckMode == .dormWifi && confirmation.hasPendingSubmission {
                    _ = await verifyDormLogin(transport, deadline: deadline, confirmation: confirmation, confirmed: confirmed)
                } else if recheckMode == .dormWifi {
                    await ipv4Internet(transport, deadline: deadline) {
                        await publish(authenticated(.dormWifi, internet: true), deadline: deadline, confirmation: confirmation, confirmed: confirmed)
                    }
                } else if try await status(publicStatus, transport: transport, deadline: deadline) {
                    await publish(authenticated(.publicWifi), deadline: deadline, confirmation: confirmation, confirmed: confirmed)
                }
            } catch {
                // Preserve the original authentication error when the shared
                // work window has no time left for a confirming request.
            }
        }
        if let confirmed = confirmation.current { return confirmed }
        guard deadline.hasWorkTime else { return CampusResult(message: safeMessage(AppError.campusTimeout), mode: confirmation.pendingRecheck ?? (mode == .auto ? nil : mode)) }
        return result
    }
    private static func authenticate(_ transport: NetworkTransport, mode: NetworkMode, preflight: Bool?, deadline: CampusAuthenticationDeadline,
                                     credentials: @escaping @Sendable () async throws -> CampusAccount?,
                                     progress: @escaping @Sendable (String) async -> Void,
                                     confirmation: CampusConfirmation, confirmed: @escaping @Sendable (CampusResult) async -> Void) async throws -> CampusResult {
        let online: Bool
        if let preflight { online = preflight } else { online = try await status(mode == .publicWifi ? publicStatus : dormStatus, transport: transport, deadline: deadline) }
        if online {
            let result = authenticated(mode)
            await publish(result, deadline: deadline, confirmation: confirmation, confirmed: confirmed)
            return result
        }
        if mode == .dormWifi {
            confirmation.setRecheckMode(.dormWifi)
            if preflight == nil {
                await ipv4Internet(transport, deadline: deadline) {
                    await publish(authenticated(.dormWifi, internet: true), deadline: deadline, confirmation: confirmation, confirmed: confirmed)
                }
                if let result = confirmation.current { return result }
            }
        }
        try transport.lease.requireValid(); try Task.checkCancellation()
        let remaining = try deadline.requestTimeout(default: deadline.workRemaining)
        guard let account = try await withDeadline(remaining, timeoutError: .campusTimeout, operation: credentials) else { return CampusResult(message: "请先添加并设置默认校园网账号", mode: mode) }
        await progress(mode == .publicWifi ? "正在登录公共 WiFi…" : "正在登录宿舍 WiFi…")
        let fields: [(String, String)]
        let endpoint: URL
        if mode == .publicWifi {
            endpoint = URL(string: "http://10.21.251.3/drcom/login")!
            fields = [("callback", "dr1002"), ("DDDDD", account.username), ("upass", account.password), ("0MKKey", "123456"),
                      ("R1", "0"), ("R2", ""), ("R3", "0"), ("R6", "0"), ("para", "00"), ("v6ip", ""),
                      ("terminal_type", "1"), ("lang", "zh-cn"), ("jsVersion", "4.1"), ("v", "1234")]
        } else {
            endpoint = URL(string: "http://10.21.221.98:801/eportal/")!
            fields = [("c", "Portal"), ("a", "login"), ("user_account", account.username + "@campus"), ("user_password", account.password), ("login_method", "1")]
        }
        confirmation.submissionStarted(mode)
        let timeout = try deadline.requestTimeout(default: 8)
        let response = try await transport.request(Addresses.query(endpoint, fields), purpose: .portal, timeout: timeout, limit: 128 * 1024, deadline: deadline.workEnd)
        guard (200...299).contains(response.status) else { throw AppError.connection }
        let accepted = try parse(response.text())
        confirmation.submissionAnswered()
        guard accepted else { throw AppError.validation("认证未通过，请检查默认账号、密码或账号状态后手动重试") }
        if mode == .dormWifi { return await verifyDormLogin(transport, deadline: deadline, confirmation: confirmation, confirmed: confirmed) }
        guard try await status(publicStatus, transport: transport, deadline: deadline) else { throw AppError.validation("认证已提交，但状态未确认，请稍后手动重试检查状态") }
        let result = CampusResult(message: "公共 WiFi 认证成功", mode: mode, completed: true)
        await publish(result, deadline: deadline, confirmation: confirmation, confirmed: confirmed)
        return result
    }
    private static func verifyDormLogin(_ transport: NetworkTransport, deadline: CampusAuthenticationDeadline, confirmation: CampusConfirmation,
                                        confirmed: @escaping @Sendable (CampusResult) async -> Void) async -> CampusResult {
        await withTaskGroup(of: CampusResult?.self) { group in
            group.addTask {
                do {
                    guard try await status(dormStatus, transport: transport, deadline: deadline) else {
                        throw AppError.validation("认证已提交，但状态未确认，请稍后手动重试检查状态")
                    }
                    return CampusResult(message: "宿舍 WiFi 认证成功", mode: .dormWifi, completed: true)
                } catch { return CampusResult(message: safeMessage(error), mode: .dormWifi) }
            }
            for address in ipv4Addresses {
                group.addTask {
                    await ipv4Probe(address, transport: transport, deadline: deadline) ? authenticated(.dormWifi, internet: true) : nil
                }
            }
            defer { group.cancelAll() }
            var failure = CampusResult(message: safeMessage(AppError.connection), mode: .dormWifi)
            for await candidate in group {
                guard let candidate else { continue }
                if candidate.completed {
                    await publish(candidate, deadline: deadline, confirmation: confirmation, confirmed: confirmed)
                    return candidate
                }
                failure = candidate
            }
            if !Task.isCancelled { confirmation.setRecheckMode(nil) }
            return failure
        }
    }
}
