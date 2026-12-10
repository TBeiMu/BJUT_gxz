import Foundation

struct CampusResult: Sendable {
    var message: String
    var mode: NetworkMode?
    var completed = false
    var needsChoice = false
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
    func record(_ result: CampusResult) -> Bool {
        lock.withLock {
            guard self.result == nil else { return false }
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
    static func status(_ url: URL, transport: NetworkTransport) async throws -> Bool {
        let response = try await transport.request(Addresses.query(url, [("callback", "dr1002")]), purpose: .portal, timeout: 8, limit: 128 * 1024)
        guard (200...299).contains(response.status) else { throw response.status >= 300 && response.status < 400 ? AppError.address : AppError.connection }
        return try parse(response.text())
    }
    private static let ipv4Addresses = ["https://connectivitycheck.platform.hicloud.com/generate_204", "https://connect.rom.miui.com/generate_204"]
    private static func ipv4Probe(_ address: String, transport: NetworkTransport) async -> Bool {
        do {
            let response = try await withDeadline(4) {
                try await transport.request(URL(string: address)!, purpose: .connectivity, timeout: 4, limit: 4096, ipv4: true)
            }
            return response.status == 204
        } catch { return false }
    }
    private static func ipv4Internet(_ transport: NetworkTransport, onConfirmed: @escaping @Sendable () async -> Void) async {
        await withTaskGroup(of: Bool.self) { group in
            for address in ipv4Addresses {
                group.addTask { await ipv4Probe(address, transport: transport) }
            }
            defer { group.cancelAll() }
            for await online in group where online { await onConfirmed(); return }
        }
    }
    private static func authenticated(_ mode: NetworkMode, internet: Bool = false) -> CampusResult {
        CampusResult(message: internet ? "宿舍 WiFi 已联网（IPv4 已验证），无需重复登录" : (mode == .publicWifi ? "公共 WiFi 已认证，无需重复登录" : "宿舍 WiFi 已认证，无需重复登录"), mode: mode, completed: true)
    }
    private static func publish(_ result: CampusResult, confirmation: CampusConfirmation,
                                confirmed: @Sendable (CampusResult) async -> Void) async {
        if !Task.isCancelled && confirmation.record(result) { await confirmed(result) }
    }
    static func login(transport: NetworkTransport, mode: NetworkMode, credentials: @escaping @Sendable () async throws -> CampusAccount?,
                      progress: @escaping @Sendable (String) async -> Void, confirmed: @escaping @Sendable (CampusResult) async -> Void) async -> CampusResult {
        let confirmation = CampusConfirmation()
        let result: CampusResult
        do {
            result = try await withDeadline(60, timeoutError: .campusTimeout) {
                await progress("正在检查校园认证状态…")
                if mode == .auto {
                    var recognized: [NetworkMode] = []
                    var timedOut = false
                    let early = await withTaskGroup(of: CampusProbe.self, returning: CampusResult?.self) { group in
                        for probeMode in [NetworkMode.publicWifi, .dormWifi] {
                            group.addTask {
                                do {
                                    let online = try await Self.status(probeMode == .publicWifi ? publicStatus : dormStatus, transport: transport)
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
                                            group.addTask { .internet(await ipv4Probe(address, transport: transport)) }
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
                            await publish(result, confirmation: confirmation, confirmed: confirmed)
                            return result
                        }
                        return nil
                    }
                    if let early { return early }
                    if recognized.count == 2 { return CampusResult(message: "公共与宿舍认证端点均返回有效状态，请选择当前 WiFi 类型后手动登录", needsChoice: true) }
                    guard let selected = recognized.first else {
                        if timedOut { throw AppError.campusTimeout }
                        return CampusResult(message: "未识别到校园认证服务，请确认校园 WiFi 或手动选择网络类型")
                    }
                    return try await authenticate(transport, mode: selected, preflight: false,
                                                  credentials: credentials, progress: progress, confirmation: confirmation, confirmed: confirmed)
                }
                return try await authenticate(transport, mode: mode, preflight: nil, credentials: credentials,
                                              progress: progress, confirmation: confirmation, confirmed: confirmed)
            }
        } catch {
            result = CampusResult(message: safeMessage(error), mode: confirmation.pendingRecheck ?? (mode == .auto ? nil : mode))
        }
        if confirmation.current == nil, let recheckMode = confirmation.pendingRecheck, transport.lease.isValid && !Task.isCancelled {
            await progress("正在通过当前 WiFi 复核校园联网状态…")
            _ = try? await withDeadline(10, timeoutError: .campusTimeout) {
                if recheckMode == .dormWifi && confirmation.hasPendingSubmission {
                    _ = await verifyDormLogin(transport, confirmation: confirmation, confirmed: confirmed)
                } else if recheckMode == .dormWifi {
                    await ipv4Internet(transport) {
                        await publish(authenticated(.dormWifi, internet: true), confirmation: confirmation, confirmed: confirmed)
                    }
                } else if try await status(publicStatus, transport: transport) {
                    await publish(authenticated(.publicWifi), confirmation: confirmation, confirmed: confirmed)
                }
            }
        }
        return confirmation.current ?? result
    }
    private static func authenticate(_ transport: NetworkTransport, mode: NetworkMode, preflight: Bool?,
                                     credentials: @escaping @Sendable () async throws -> CampusAccount?,
                                     progress: @escaping @Sendable (String) async -> Void,
                                     confirmation: CampusConfirmation, confirmed: @escaping @Sendable (CampusResult) async -> Void) async throws -> CampusResult {
        let online: Bool
        if let preflight { online = preflight } else { online = try await status(mode == .publicWifi ? publicStatus : dormStatus, transport: transport) }
        if online {
            let result = authenticated(mode)
            await publish(result, confirmation: confirmation, confirmed: confirmed)
            return result
        }
        if mode == .dormWifi {
            confirmation.setRecheckMode(.dormWifi)
            if preflight == nil {
                await ipv4Internet(transport) {
                    await publish(authenticated(.dormWifi, internet: true), confirmation: confirmation, confirmed: confirmed)
                }
                if let result = confirmation.current { return result }
            }
        }
        try transport.lease.requireValid(); try Task.checkCancellation()
        guard let account = try await credentials() else { return CampusResult(message: "请先添加并设置默认校园网账号", mode: mode) }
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
        let response = try await transport.request(Addresses.query(endpoint, fields), purpose: .portal, timeout: 8, limit: 128 * 1024)
        guard (200...299).contains(response.status) else { throw AppError.connection }
        let accepted = try parse(response.text())
        confirmation.submissionAnswered()
        guard accepted else { throw AppError.validation("认证未通过，请检查默认账号、密码或账号状态后手动重试") }
        if mode == .dormWifi { return await verifyDormLogin(transport, confirmation: confirmation, confirmed: confirmed) }
        guard try await status(publicStatus, transport: transport) else { throw AppError.validation("认证已提交，但状态未确认，请稍后手动重试检查状态") }
        let result = CampusResult(message: "公共 WiFi 认证成功", mode: mode, completed: true)
        await publish(result, confirmation: confirmation, confirmed: confirmed)
        return result
    }
    private static func verifyDormLogin(_ transport: NetworkTransport, confirmation: CampusConfirmation,
                                        confirmed: @escaping @Sendable (CampusResult) async -> Void) async -> CampusResult {
        await withTaskGroup(of: CampusResult?.self) { group in
            group.addTask {
                do {
                    guard try await status(dormStatus, transport: transport) else {
                        throw AppError.validation("认证已提交，但状态未确认，请稍后手动重试检查状态")
                    }
                    return CampusResult(message: "宿舍 WiFi 认证成功", mode: .dormWifi, completed: true)
                } catch { return CampusResult(message: safeMessage(error), mode: .dormWifi) }
            }
            for address in ipv4Addresses {
                group.addTask {
                    await ipv4Probe(address, transport: transport) ? authenticated(.dormWifi, internet: true) : nil
                }
            }
            defer { group.cancelAll() }
            var failure = CampusResult(message: safeMessage(AppError.connection), mode: .dormWifi)
            for await candidate in group {
                guard let candidate else { continue }
                if candidate.completed {
                    await publish(candidate, confirmation: confirmation, confirmed: confirmed)
                    return candidate
                }
                failure = candidate
            }
            if !Task.isCancelled { confirmation.setRecheckMode(nil) }
            return failure
        }
    }
}
