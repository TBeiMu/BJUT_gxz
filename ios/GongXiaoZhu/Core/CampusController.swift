import Foundation

extension AppState {
    func loginCampus(isMobileDataRetry: Bool = false) {
        guard !campusRunning, accountError == nil else { return }
        cancelCampusWifiReadyWait()
        do {
            let route = try network.route(.wifiOnly); let transport = NetworkTransport(route: route)
            let accountID = accounts.defaultAccountID; let mode = accounts.settings.networkMode; let repository = accountStore
            let deadline = CampusAuthenticationDeadline()
            let taskID = UUID()
            campusTransport = transport; campusRecoveryTransports = []; campusActiveTaskID = taskID
            campusCredentialsSubmitted = false
            campusExpiredByDeadline = false
            campusRunning = true; campusConfirmed = false; campusNeedsChoice = false
            campusMessage = isMobileDataRetry ? "正在重新连接…" : "正在检查校园认证状态…"
            if !isMobileDataRetry {
                campusRetryGeneration &+= 1
                campusRetryContext = CampusMobileDataRetryContext(
                    generation: campusRetryGeneration,
                    wifiEpoch: route.epoch,
                    wifiIdentity: route.wifiIdentity,
                    accountID: accountID,
                    mode: mode,
                    taskID: taskID,
                    baseline: network.mobileDataState,
                    retryEligible: accounts.settings.autoLogin && accountID != nil
                )
            }
            syncCampusMobileDataObservation()
            WorkLifetime.shared.begin("campus", title: "校园网认证") { [weak self] in self?.expireCampus(transport: transport) }
            campusDeadlineTask = Task { [weak self] in
                let remaining = deadline.workRemaining
                if remaining > 0 { try? await Task.sleep(for: .seconds(remaining)) }
                guard !Task.isCancelled else { return }
                self?.expireCampus(transport: transport)
            }
            campusTask = Task {
                let result = await CampusAuthentication.login(
                    transport: transport,
                    mode: mode,
                    deadline: deadline,
                    credentials: {
                        try transport.lease.requireValid(); guard let accountID else { return nil }; return try await repository.credentials(accountID)
                    },
                    progress: { [weak self] text in await self?.campusProgress(text, transport: transport) },
                    confirmed: { [weak self] result in await self?.campusSuccess(result, transport: transport) },
                    onCredentialsSubmitting: { [weak self] in
                        await MainActor.run {
                            guard let self, self.campusTransport === transport else { return }
                            self.campusCredentialsSubmitted = true
                        }
                    },
                    recoverTransport: { [weak self] in
                        guard let self else { return nil }
                        return await self.recoverCampusTransport(for: transport, originalEpoch: route.epoch, deadline: deadline)
                    }
                )
                // Keep the same monotonic end point for request cleanup.  A
                // late response cannot extend the 15 second work window or
                // the eight second cleanup budget.
                await transport.closeAndDrain(until: deadline.cleanupEnd)
                let extras = self.campusRecoveryTransports
                self.campusRecoveryTransports = []
                for extra in extras { await extra.closeAndDrain(until: deadline.cleanupEnd) }
                guard self.campusTransport === transport else { return }
                self.campusDeadlineTask?.cancel(); self.campusDeadlineTask = nil
                let stillValid = route.epoch == self.network.wifiEpoch && !Task.isCancelled
                let canRetry = route.epoch == self.network.wifiEpoch && (!Task.isCancelled || self.campusExpiredByDeadline)
                if stillValid && !self.campusConfirmed {
                    self.campusMessage = result.message; self.campusNeedsChoice = result.needsChoice
                    self.updateCampusRetryAfterResult(taskID: taskID, isRetry: isMobileDataRetry, confirmed: false, reason: result.failureReason)
                } else if self.campusConfirmed {
                    self.clearCampusRetryContext()
                }
                self.campusRunning = false; self.campusTask = nil; self.campusTransport = nil; self.campusActiveTaskID = nil
                WorkLifetime.shared.end("campus", success: self.campusConfirmed)
                if !self.active { self.campusFinishedInBackground = true }
                if self.campusConfirmed && stillValid && self.active, let accountID { self.lookupName(accountID) }
                self.syncCampusMobileDataObservation()
                if self.active && canRetry { _ = self.evaluatePendingCampusRetry() }
                self.stopMonitoringIfIdle()
            }
        } catch { campusMessage = safeMessage(error) }
    }

    func recoverCampusTransport(for primary: NetworkTransport, originalEpoch: UInt64, deadline: CampusAuthenticationDeadline) async -> NetworkTransport? {
        guard campusTransport === primary, primary.lease.isValid, !campusCredentialsSubmitted,
              originalEpoch == network.wifiEpoch, deadline.hasWorkTime else { return nil }
        let waitSeconds = min(0.35, deadline.workRemaining)
        if waitSeconds > 0 { try? await Task.sleep(for: .seconds(waitSeconds)) }
        guard !Task.isCancelled, campusTransport === primary, primary.lease.isValid, !campusCredentialsSubmitted,
              originalEpoch == network.wifiEpoch, deadline.hasWorkTime else { return nil }
        guard let refreshedRoute = try? network.route(.wifiOnly), refreshedRoute.epoch == originalEpoch else { return nil }
        let fresh = NetworkTransport(route: refreshedRoute)
        campusRecoveryTransports.append(fresh)
        return fresh
    }

    func scheduleCampusWifiReadyWait() {
        guard campusWifiReadyTask == nil else { return }
        campusMessage = "正在连接…"
        campusWifiReadyTask = Task { [weak self] in
            try? await Task.sleep(for: .milliseconds(2500))
            guard !Task.isCancelled, let self else { return }
            self.campusWifiReadyTask = nil
            if self.active && !self.campusRunning && !self.automaticCampusUsed && !self.autoSuppressed &&
                self.accounts.settings.autoLogin && self.accountError == nil && self.accounts.defaultAccount != nil && self.network.wifiAvailable {
                self.automaticCampusUsed = true
                self.loginCampus()
            }
        }
    }

    func cancelCampusWifiReadyWait() {
        campusWifiReadyTask?.cancel()
        campusWifiReadyTask = nil
    }

    func mobileDataChanged(_ next: MobileDataState) {
        guard var ctx = campusRetryContext, ctx.retryEligible, !ctx.retryConsumed else { return }
        switch (ctx.baseline, next) {
        case (.unknown, .known):
            ctx.baseline = next
            campusRetryContext = ctx
        case (.known(enabled: true), .known(enabled: false)):
            ctx.baseline = next
            ctx.retryPending = true
            campusRetryContext = ctx
            _ = evaluatePendingCampusRetry()
        case (.known(enabled: false), .known(enabled: true)):
            ctx.baseline = next
            ctx.retryPending = false
            campusRetryContext = ctx
        default:
            break
        }
    }

    func updateCampusRetryAfterResult(taskID: UUID, isRetry: Bool, confirmed: Bool, reason: CampusFailureReason?) {
        guard var ctx = campusRetryContext, ctx.taskID == taskID else { return }
        if confirmed {
            clearCampusRetryContext()
            return
        }
        if isRetry || ctx.retryConsumed {
            ctx.retryEligible = false; ctx.retryPending = false; ctx.retryConsumed = true; ctx.failureReason = reason
            campusRetryContext = ctx
            return
        }
        if let reason, reason.retryableOnMobileDataOff {
            ctx.failureReason = reason
            ctx.retryEligible = accounts.settings.autoLogin && accounts.defaultAccountID != nil
            campusRetryContext = ctx
        } else {
            clearCampusRetryContext()
        }
    }

    @discardableResult
    func evaluatePendingCampusRetry() -> Bool {
        guard var ctx = campusRetryContext, ctx.retryEligible, ctx.retryPending, !ctx.retryConsumed else { return false }
        guard let reason = ctx.failureReason, reason.retryableOnMobileDataOff else {
            clearCampusRetryContext()
            return false
        }
        guard active, !campusRunning, campusTask == nil, campusTransport == nil,
              accountError == nil, accounts.settings.autoLogin, !autoSuppressed else { return false }
        guard network.wifiReady, network.wifiAvailable, network.wifiEpoch == ctx.wifiEpoch else {
            clearCampusRetryContext()
            return false
        }
        if let oldID = ctx.wifiIdentity, let currentID = network.wifiIdentity, oldID != currentID {
            clearCampusRetryContext()
            return false
        }
        guard let currentAccountID = accounts.defaultAccountID, currentAccountID == ctx.accountID,
              accounts.settings.networkMode == ctx.mode else {
            clearCampusRetryContext()
            return false
        }
        guard case .known(enabled: false) = network.mobileDataState else {
            ctx.retryPending = false
            campusRetryContext = ctx
            return false
        }
        ctx.retryEligible = false; ctx.retryPending = false; ctx.retryConsumed = true
        campusRetryContext = ctx
        automaticCampusUsed = true
        syncCampusMobileDataObservation()
        loginCampus(isMobileDataRetry: true)
        return true
    }

    func clearCampusRetryContext() {
        campusRetryContext = nil
        syncCampusMobileDataObservation()
    }

    func syncCampusMobileDataObservation() {
        let needed = active && accountError == nil && accounts.settings.autoLogin && network.wifiAvailable &&
            campusRetryContext.map { ctx in
                ctx.retryEligible && !ctx.retryConsumed && (campusRunning || ctx.failureReason?.retryableOnMobileDataOff == true)
            } == true
        network.setMobileDataObservation(needed)
    }

    func campusProgress(_ text: String, transport: NetworkTransport) { guard campusTransport === transport, transport.lease.isValid, !campusConfirmed else { return }; campusMessage = text }
    func campusSuccess(_ result: CampusResult, transport: NetworkTransport) {
        guard campusTransport === transport, transport.lease.isValid, transport.route.epoch == network.wifiEpoch else { return }
        campusConfirmed = true; campusMessage = result.message
        clearCampusRetryContext()
    }
    func expireCampus(transport: NetworkTransport) {
        guard campusTransport === transport, campusRunning, transport.lease.isValid else { return }
        campusExpiredByDeadline = true
        transport.cancel()
        campusRecoveryTransports.forEach { $0.cancel() }
        campusTask?.cancel(); campusNeedsChoice = false
        campusDeadlineTask?.cancel(); campusDeadlineTask = nil
        if !campusConfirmed {
            campusMessage = "登录超时，已停止；请手动检查联网状态"
            if let taskID = campusActiveTaskID {
                updateCampusRetryAfterResult(taskID: taskID, isRetry: campusRetryContext?.retryConsumed == true, confirmed: false,
                                             reason: campusCredentialsSubmitted ? .verificationTimedOut : .timedOut)
            }
        }
    }
    func cancelCampus(byUser: Bool = true) {
        if byUser {
            cancelCampusWifiReadyWait()
            clearCampusRetryContext()
        }
        campusDeadlineTask?.cancel(); campusDeadlineTask = nil
        campusTransport?.cancel()
        campusRecoveryTransports.forEach { $0.cancel() }
        campusTask?.cancel()
        if campusRunning { campusConfirmed = false; campusMessage = "认证已停止，正在清理请求" }
    }
    func waitCampus() async { cancelCampus(); let old = campusTask; await old?.value }
    func lookupName(_ id: String) {
        guard nameTask == nil, active, accounts.accounts.first(where: { $0.id == id })?.hasNameOpportunity == true else { return }
        do {
            let transport = NetworkTransport(route: try network.route(.wifiOnly)); nameTransport = transport
            nameTask = Task {
                do {
                    if let account = try await accountStore.beginNameLookup(id, lease: transport.lease) {
                        let session = ScheduleSession(transport: transport)
                        let identity = try await withDeadline(30) { try await session.accountIdentity(account) }
                        let next = try await accountStore.fillName(identity, account: account, lease: transport.lease)
                        if transport.lease.isValid { accounts = next }
                        await session.close()
                    }
                } catch {
                    if case AppError.validation(let text) = error, transport.lease.isValid { message = text }
                }
                await transport.closeAndDrain()
                if nameTransport === transport { nameTask = nil; nameTransport = nil }
                if active, let data = try? await accountStore.load() { accounts = data }
            }
        } catch { }
    }
    func cancelName() { nameTransport?.cancel(); nameTask?.cancel() }
    func waitAccountTasks() async { await waitCampus(); cancelName(); await nameTask?.value; await stopBilling() }
    func beginAccountEdit(_ id: String? = nil) async {
        await waitAccountTasks()
        do { let original: CampusAccount?; if let id { original = try await accountStore.credentials(id) } else { original = nil }; accountEdit = AccountEdit(original: original) } catch { notify(error) }
    }
    func saveAccount(_ draft: CampusAccount, original: CampusAccount?) async -> Bool {
        await waitAccountTasks()
        do {
            accounts = try await accountStore.save(draft, original: original); accountError = nil
            billing = nil; billingCanOffline = false; billingStatus = ""; billingResultDeadline = nil
            await billingCache.clear(); await loadTraffic()
            if let identity = schedule.identity { let lease = OperationLease(); accounts = (try? await accountStore.fillName(identity, lease: lease)) ?? accounts }
            accountEdit = nil; return true
        } catch { notify(error); return false }
    }
    func deleteAccount(_ id: String) async { await waitAccountTasks(); do { accounts = try await accountStore.delete(id); billing = nil; billingStatus = ""; billingResultDeadline = nil; await billingCache.clear(); await restoreBilling() } catch { notify(error) } }
    func setDefault(_ id: String) async { clearCampusRetryContext(); await stopBilling(); do { accounts = try await accountStore.setDefault(id); billing = nil; billingStatus = ""; billingResultDeadline = nil; await billingCache.clear(); await loadTraffic() } catch { notify(error) } }
    func saveSettings(_ settings: CampusSettings) async { guard !settingsSaving else { return }; settingsSaving = true; defer { settingsSaving = false }; clearCampusRetryContext(); await waitCampus(); cancelName(); await nameTask?.value; do { accounts = try await accountStore.settings(settings) } catch { notify(error) } }
}
