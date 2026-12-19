import Foundation

enum CampusFailureReason: String, Sendable, Equatable {
    case connection, networkUnreachable, dnsFailure, timedOut, verificationTimedOut, unconfirmed
    case rejected, accountRestricted, manualActionRequired, needsChoice, redirect, response
    case noAccount, storageUnavailable, cancelled, deviceOffline, wifiChanged

    var retryableOnMobileDataOff: Bool {
        switch self {
        case .connection, .networkUnreachable, .dnsFailure, .timedOut, .verificationTimedOut, .unconfirmed: true
        default: false
        }
    }

    var isTransientNetworkFailure: Bool {
        switch self {
        case .connection, .networkUnreachable, .dnsFailure: true
        default: false
        }
    }
}

private struct CampusFailureError: Error, Sendable {
    let error: AppError
    let reason: CampusFailureReason
}

struct CampusResult: Sendable {
    var message: String
    var mode: NetworkMode?
    var completed = false
    var needsChoice = false
    var failureReason: CampusFailureReason?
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
    case status(NetworkMode, Bool), timedOut, transientFailure(CampusFailureReason), unrecognized
    case internet(Bool)
}
private final class CampusConfirmation: @unchecked Sendable {
    private let lock = NSLock()
    private var result: CampusResult?
    private var recheckMode: NetworkMode?
    private var submissionPending = false
    private var submittedCredentials = false
    private var activeTransport: NetworkTransport?
    var current: CampusResult? { lock.withLock { result } }
    var pendingRecheck: NetworkMode? { lock.withLock { recheckMode } }
    var hasPendingSubmission: Bool { lock.withLock { submissionPending } }
    var didSubmitCredentials: Bool { lock.withLock { submittedCredentials } }
    var currentTransport: NetworkTransport? { lock.withLock { activeTransport } }
    func setActiveTransport(_ transport: NetworkTransport) { lock.withLock { activeTransport = transport } }
    func setRecheckMode(_ mode: NetworkMode?) { lock.withLock { recheckMode = mode } }
    func submissionStarted(_ mode: NetworkMode) { lock.withLock { recheckMode = mode; submissionPending = true; submittedCredentials = true } }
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
    private static func classifyError(_ error: Error, afterSubmission: Bool) -> CampusFailureReason {
        if let failure = error as? CampusFailureError { return failure.reason }
        if let appError = error as? AppError {
            switch appError {
            case .campusTimeout: return afterSubmission ? .verificationTimedOut : .timedOut
            case .connection: return .connection
            case .address: return .redirect
            case .response: return .response
            case .cancelled: return .cancelled
            case .networkChanged, .wifiRequired: return .wifiChanged
            case .storage: return .storageUnavailable
            case .validation: return .rejected
            default: return .connection
            }
        }
        if error is CancellationError { return .cancelled }
        return .connection
    }

    static func login(transport: NetworkTransport, mode: NetworkMode, deadline: CampusAuthenticationDeadline = CampusAuthenticationDeadline(),
                      credentials: @escaping @Sendable () async throws -> CampusAccount?,
                      progress: @escaping @Sendable (String) async -> Void,
                      confirmed: @escaping @Sendable (CampusResult) async -> Void,
                      onCredentialsSubmitting: (@Sendable () async -> Void)? = nil,
                      recoverTransport: (@Sendable () async -> NetworkTransport?)? = nil) async -> CampusResult {
        let confirmation = CampusConfirmation()
        var activeTransport = transport
        confirmation.setActiveTransport(activeTransport)
        var recoveryUsed = false
        var result: CampusResult
        do {
            guard deadline.hasWorkTime else { throw AppError.campusTimeout }
            await progress("正在检查校园认证状态…")
            if mode == .auto {
                var outcome = await recognize(activeTransport, deadline: deadline, confirmation: confirmation, confirmed: confirmed)
                if outcome.early == nil && outcome.recognized.isEmpty && !outcome.timedOut,
                   outcome.transientFailure != nil, !recoveryUsed, let recovered = await recoverTransport?() {
                    recoveryUsed = true
                    activeTransport = recovered
                    confirmation.setActiveTransport(activeTransport)
                    outcome = await recognize(activeTransport, deadline: deadline, confirmation: confirmation, confirmed: confirmed)
                }
                if let early = outcome.early { result = early }
                else if outcome.recognized.count == 2 {
                    result = CampusResult(message: "公共与宿舍认证端点均返回有效状态，请选择当前 WiFi 类型后手动登录", needsChoice: true, failureReason: .needsChoice)
                } else if let selected = outcome.recognized.first {
                    result = try await authenticate(activeTransport, mode: selected, preflight: false, deadline: deadline,
                                                    recoveryUsed: recoveryUsed, credentials: credentials, progress: progress,
                                                    confirmation: confirmation, confirmed: confirmed,
                                                    onCredentialsSubmitting: onCredentialsSubmitting, recoverTransport: recoverTransport)
                } else if outcome.timedOut {
                    throw AppError.campusTimeout
                } else {
                    result = CampusResult(message: "未识别到校园认证服务，请确认校园 WiFi 或手动选择网络类型",
                                          failureReason: outcome.transientFailure ?? .response)
                }
            } else {
                result = try await authenticate(activeTransport, mode: mode, preflight: nil, deadline: deadline,
                                                recoveryUsed: recoveryUsed, credentials: credentials, progress: progress,
                                                confirmation: confirmation, confirmed: confirmed,
                                                onCredentialsSubmitting: onCredentialsSubmitting, recoverTransport: recoverTransport)
            }
        } catch {
            let displayError: Error = (error as? CampusFailureError)?.error ?? error
            let reason = classifyError(error, afterSubmission: confirmation.didSubmitCredentials)
            result = CampusResult(message: safeMessage(displayError), mode: confirmation.pendingRecheck ?? (mode == .auto ? nil : mode), failureReason: reason)
        }
        let finalTransport = confirmation.currentTransport ?? activeTransport
        if confirmation.current == nil, let recheckMode = confirmation.pendingRecheck, deadline.hasWorkTime, finalTransport.lease.isValid && !Task.isCancelled {
            await progress("正在通过当前 WiFi 复核校园联网状态…")
            do {
                if recheckMode == .dormWifi && confirmation.hasPendingSubmission {
                    _ = await verifyDormLogin(finalTransport, deadline: deadline, confirmation: confirmation, confirmed: confirmed)
                } else if recheckMode == .dormWifi {
                    await ipv4Internet(finalTransport, deadline: deadline) {
                        await publish(authenticated(.dormWifi, internet: true), deadline: deadline, confirmation: confirmation, confirmed: confirmed)
                    }
                } else if try await status(publicStatus, transport: finalTransport, deadline: deadline) {
                    await publish(authenticated(.publicWifi), deadline: deadline, confirmation: confirmation, confirmed: confirmed)
                }
            } catch {
                // Preserve the original authentication error when the shared
                // work window has no time left for a confirming request.
            }
        }
        if let confirmed = confirmation.current { return confirmed }
        guard deadline.hasWorkTime else {
            return CampusResult(message: safeMessage(AppError.campusTimeout),
                                mode: confirmation.pendingRecheck ?? (mode == .auto ? nil : mode),
                                failureReason: confirmation.didSubmitCredentials ? .verificationTimedOut : .timedOut)
        }
        return result
    }

    private static func recognize(_ transport: NetworkTransport, deadline: CampusAuthenticationDeadline,
                                  confirmation: CampusConfirmation,
                                  confirmed: @escaping @Sendable (CampusResult) async -> Void) async -> (early: CampusResult?, recognized: [NetworkMode], timedOut: Bool, transientFailure: CampusFailureReason?) {
        var recognized: [NetworkMode] = []
        var timedOut = false
        var transientFailure: CampusFailureReason?
        let early = await withTaskGroup(of: CampusProbe.self, returning: CampusResult?.self) { group in
            for probeMode in [NetworkMode.publicWifi, .dormWifi] {
                group.addTask {
                    do {
                        let online = try await Self.status(probeMode == .publicWifi ? publicStatus : dormStatus, transport: transport, deadline: deadline)
                        return .status(probeMode, online)
                    } catch AppError.campusTimeout { return .timedOut }
                    catch AppError.connection { return .transientFailure(.connection) }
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
                case .transientFailure(let reason): transientFailure = transientFailure ?? reason; continue
                case .unrecognized: continue
                case .internet(true): result = authenticated(.dormWifi, internet: true)
                case .internet(false): continue
                }
                await publish(result, deadline: deadline, confirmation: confirmation, confirmed: confirmed)
                return result
            }
            return nil
        }
        return (early, recognized, timedOut, transientFailure)
    }

    private static func authenticate(_ transport: NetworkTransport, mode: NetworkMode, preflight: Bool?, deadline: CampusAuthenticationDeadline,
                                     recoveryUsed: Bool,
                                     credentials: @escaping @Sendable () async throws -> CampusAccount?,
                                     progress: @escaping @Sendable (String) async -> Void,
                                     confirmation: CampusConfirmation, confirmed: @escaping @Sendable (CampusResult) async -> Void,
                                     onCredentialsSubmitting: (@Sendable () async -> Void)?,
                                     recoverTransport: (@Sendable () async -> NetworkTransport?)?) async throws -> CampusResult {
        var activeTransport = transport
        let online: Bool
        if let preflight { online = preflight }
        else {
            let endpoint = mode == .publicWifi ? publicStatus : dormStatus
            do {
                online = try await status(endpoint, transport: activeTransport, deadline: deadline)
            } catch {
                let reason = classifyError(error, afterSubmission: false)
                if !recoveryUsed && reason.isTransientNetworkFailure, let fresh = await recoverTransport?() {
                    activeTransport = fresh
                    confirmation.setActiveTransport(activeTransport)
                    online = try await status(endpoint, transport: activeTransport, deadline: deadline)
                } else {
                    throw error
                }
            }
        }
        if online {
            let result = authenticated(mode)
            await publish(result, deadline: deadline, confirmation: confirmation, confirmed: confirmed)
            return result
        }
        if mode == .dormWifi {
            confirmation.setRecheckMode(.dormWifi)
            if preflight == nil {
                await ipv4Internet(activeTransport, deadline: deadline) {
                    await publish(authenticated(.dormWifi, internet: true), deadline: deadline, confirmation: confirmation, confirmed: confirmed)
                }
                if let result = confirmation.current { return result }
            }
        }
        try activeTransport.lease.requireValid(); try Task.checkCancellation()
        let remaining = try deadline.requestTimeout(default: deadline.workRemaining)
        guard let account = try await withDeadline(remaining, timeoutError: .campusTimeout, operation: credentials) else {
            return CampusResult(message: "请先添加并设置默认校园网账号", mode: mode, failureReason: .noAccount)
        }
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
        await onCredentialsSubmitting?()
        let timeout = try deadline.requestTimeout(default: 8)
        let response = try await activeTransport.request(Addresses.query(endpoint, fields), purpose: .portal, timeout: timeout, limit: 128 * 1024, deadline: deadline.workEnd)
        guard (200...299).contains(response.status) else { throw AppError.connection }
        let accepted = try parse(response.text())
        confirmation.submissionAnswered()
        guard accepted else {
            throw CampusFailureError(error: .validation("认证未通过，请检查默认账号、密码或账号状态后手动重试"), reason: .rejected)
        }
        if mode == .dormWifi { return await verifyDormLogin(activeTransport, deadline: deadline, confirmation: confirmation, confirmed: confirmed) }
        guard try await status(publicStatus, transport: activeTransport, deadline: deadline) else {
            throw CampusFailureError(error: .validation("认证已提交，但状态未确认，请稍后手动重试检查状态"), reason: .unconfirmed)
        }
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
                        throw CampusFailureError(error: .validation("认证已提交，但状态未确认，请稍后手动重试检查状态"), reason: .unconfirmed)
                    }
                    return CampusResult(message: "宿舍 WiFi 认证成功", mode: .dormWifi, completed: true)
                } catch {
                    let displayError: Error = (error as? CampusFailureError)?.error ?? error
                    return CampusResult(message: safeMessage(displayError), mode: .dormWifi,
                                        failureReason: classifyError(error, afterSubmission: true))
                }
            }
            for address in ipv4Addresses {
                group.addTask {
                    await ipv4Probe(address, transport: transport, deadline: deadline) ? authenticated(.dormWifi, internet: true) : nil
                }
            }
            defer { group.cancelAll() }
            var failure = CampusResult(message: safeMessage(AppError.connection), mode: .dormWifi, failureReason: .connection)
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
