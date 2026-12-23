import Foundation

extension AppState {
    func loadTraffic() async {
        guard accountError == nil, let owner = accounts.defaultAccount?.trafficID else { trafficHistory = nil; return }
        if trafficHistory?.owner != owner { trafficHistory = nil }
        let loaded = await accountStore.trafficHistory(owner)
        guard accounts.defaultAccount?.trafficID == owner, accountError == nil, !Task.isCancelled else { return }
        trafficHistory = loaded
    }
    func restoreBilling() async {
        await loadTraffic()
        guard let account = accounts.defaultAccount else { billing = nil; return }
        let snapshot = await billingCache.load(account.id)
        guard accounts.defaultAccountID == account.id else { return }
        billing = snapshot; billingCached = snapshot != nil; billingCanOffline = false
    }
    func cancelBilling() {
        if billingStatus == "正在查询…" { billingStatus = "" }
        let session = billingSession; session?.transport.cancel(); billingTask?.cancel(); billingCanOffline = false; billingCaptcha = nil; billingCode = ""; billingPage = nil; billingPrefill = nil
        billingGeneration = UUID(); let generation = billingGeneration; billingBusy = false
        if let session { Task { await session.close(); if self.billingSession === session && self.billingGeneration == generation { self.billingSession = nil } } }
    }
    func stopBilling() async {
        cancelBilling(); await billingTask?.value
        if let session = billingSession { await session.close(); if billingSession === session { billingSession = nil } }
        billingBusy = false
    }
    func refreshBilling(web: Bool = false) {
        guard !billingBusy, accountError == nil, let id = accounts.defaultAccountID, network.ready, network.wifiAvailable else { return }
        billingResultDeadline = nil
        automaticBillingUsed = true; billingBusy = true; billingCanOffline = false; billingStatus = "正在查询…"
        billingGeneration = UUID(); let generation = billingGeneration
        billingTask = Task {
            do {
                let account = try await accountStore.credentials(id)
                let session: BillingSession
                if let previous = billingSession, previous.transport.lease.isValid, !web { session = previous }
                else { if let old = billingSession { await old.close() }; session = BillingSession(transport: NetworkTransport(route: try network.route(.wifiOnly))); billingSession = session }
                guard billingGeneration == generation, active, accounts.defaultAccountID == id else { throw AppError.cancelled }
                if web {
                    let page = try await session.openWeb(account); let prefill = await session.prefill()
                    try session.transport.lease.requireValid(); guard active, accounts.defaultAccountID == id else { throw AppError.cancelled }
                    billingPage = page; billingPrefill = prefill
                } else {
                    let code: String? = billingCaptcha == nil ? nil : billingCode.trimmed
                    let result = try await session.refresh(account, code: code); try await acceptBilling(result, session: session, id: id, generation: generation)
                }
            } catch { if billingGeneration == generation { await billingFailed(error, id: id) } }
            if billingGeneration == generation { billingBusy = false; billingTask = nil }
        }
    }
    func acceptBilling(_ result: BillingSnapshot, session: BillingSession, id: String, generation: UUID) async throws {
        try Task.checkCancellation()
        try session.transport.lease.requireValid()
        guard active, billingGeneration == generation, billingSession === session, accountError == nil,
              let account = accounts.defaultAccount, account.id == id else { throw AppError.conflict }
        billing = result; billingCached = false; billingCanOffline = result.deviceError == nil; billingStatus = result.notice ?? "查询成功"
        billingResultDeadline = result.notice == nil ? ContinuousClock.now.advanced(by: .milliseconds(1500)) : nil
        billingCaptcha = nil; billingCode = ""; billingPage = nil; billingPrefill = nil
        await billingCache.save(accountID: id, snapshot: result, lease: session.transport.lease)
        guard let point = TrafficPoint(result), billingGeneration == generation else { return }
        let history = await accountStore.trafficHistory(account.trafficID, new: point, lease: session.transport.lease)
        if let history, accounts.defaultAccount?.trafficID == account.trafficID, billingGeneration == generation,
           session.transport.lease.isValid, !Task.isCancelled { trafficHistory = history }
    }
    func billingFailed(_ error: Error, id: String) async {
        guard accounts.defaultAccountID == id, !Task.isCancelled else { return }
        billingCanOffline = false
        if let session = billingSession, session.transport.lease.isValid, let issue = error as? BillingIssue {
            billingStatus = issue.localizedDescription
            if issue == .captcha || issue == .captchaRejected { billingCaptcha = await session.captchaImage(); billingCode = "" }
            if issue == .accountMismatch || issue == .expired { billing = nil; await billingCache.clear(); await session.close(); billingSession = nil }
        } else {
            billingStatus = "查询失败"
            billingResultDeadline = ContinuousClock.now.advanced(by: .milliseconds(1500))
        }
    }
    func submitBillingPage(token: String, values: [String: String]) {
        guard !billingBusy, let session = billingSession, let id = accounts.defaultAccountID else { return }; billingBusy = true
        billingResultDeadline = nil
        billingStatus = "正在查询…"
        billingGeneration = UUID(); let generation = billingGeneration
        billingTask = Task {
            do {
                let result = try await session.submitWeb(token: token, password: values["password"] ?? "", code: values["code"] ?? "")
                try session.transport.lease.requireValid(); guard active, accounts.defaultAccountID == id else { throw AppError.cancelled }
                switch result {
                case .page(let page): billingPage = page
                case .success(let result): try await acceptBilling(result, session: session, id: id, generation: generation)
                }
            } catch { if billingGeneration == generation { await billingFailed(error, id: id) } }
            if billingGeneration == generation { billingBusy = false; billingTask = nil }
        }
    }
    func offlineDevice(_ device: OnlineDevice) async {
        guard billingCanOffline, !billingBusy, let session = billingSession, network.wifiAvailable else { return }
        let accountID = accounts.defaultAccountID
        autoSuppressed = true; await waitCampus(); guard session.transport.lease.isValid else { return }
        billingResultDeadline = nil
        billingBusy = true; billingCanOffline = false; billingStatus = "正在注销设备…"; await billingCache.clear()
        do { try await session.offline(device); try session.transport.lease.requireValid(); billingStatus = "注销已确认，请刷新核对" }
        catch { if accounts.defaultAccountID == accountID { billingStatus = "注销未确认，请刷新核对" } }
        billingBusy = false
    }
}
