//
// Copyright (c) 2026 AmatsuZero. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
//

import XCTest
import CryptoKit
@testable import ODAIKitIdentity

final class IndexStoreTests: XCTestCase {
    func testImmutablePublishCASReadLeaseAndWholeLineageDelete() async throws {
        let storeRoot = try temporaryRoot(); let indexRoot = try temporaryRoot()
        let keys = IndexTestKeys(); let identity = try IdentityStore(root: storeRoot, purpose: "identity",
            authorizationProvider: IndexTestAuthority(), keyProvider: keys, wallClock: IndexClock(), monotonicClock: IndexMono())
        let grant = try indexGrant(); let candidate = try await identity.createCandidate(grant)
        let backend = try FixtureIdentityBackend.system()
        let enrolled = try await identity.enroll(IdentityProbe(fixtureID: "fixture", vector: [1, 2]), candidate: candidate,
            grant: grant, options: EnrollmentOptions(qualityFloor: 0.8, qualityPolicyId: "q", revision: "1"), backend: backend)
        let template = try XCTUnwrap(enrolled.templateRef)
        let index = try await IndexStore.open(root: indexRoot, identityStore: identity, keyProvider: keys,
                                              buildIndex: { _, _ in Data([1]) })
        let policy = try ThresholdPolicy(id: "identify", revision: "1", embeddingSpace: template.embeddingSpaceId,
            scoreMetric: "cosine", scoreDirection: .higherIsBetter, calibrationStatus: .verified,
            kind: .identification, threshold: 0.5, qualityFloor: 0.8, operatingPoint: "fixture", datasetRevision: "fixture", gallerySizeRange: 1...32, enrollmentRule: "one", effectiveAuthorizationEpoch: 0)
        let builder = try await index.createGalleryBuilder(grant: grant, policy: policy, backend: backend)
        try await builder.addTemplate(template, grant: grant)
        let published = try await builder.publish()
        let summary = try await index.snapshotSummary(published)
        XCTAssertEqual(summary.members.count, 1)
        XCTAssertNil(summary.parent)
        let lease = try await index.acquireIndexReadLease(published, grant: grant)
        let second = try await index.createGalleryBuilder(baseGalleryRef: published, grant: grant, policy: policy, backend: backend)
        let deletion = try await index.deleteGallery(published, ownership: try OwnershipAuthorization(storeId: identity.storeId, evidenceRef: "owner"))
        let pendingStatus = try await index.awaitDeletion(deletion)
        XCTAssertEqual(pendingStatus, .purgePending)
        do {
            _ = try await index.snapshotSummary(published)
            XCTFail("deleted gallery revision remained readable")
        } catch {
            XCTAssertEqual((error as? IdentityError)?.code, .galleryRevisionGone)
        }
        await lease.close()
        let purgedStatus = try await index.awaitDeletion(deletion)
        XCTAssertEqual(purgedStatus, .purged)
        await second.close()
        await index.close()
        let reopened = try await IndexStore.open(root: indexRoot, identityStore: identity, keyProvider: keys, buildIndex: { _, _ in Data([1]) })
        let repeated = try await reopened.deleteGallery(published, ownership: try OwnershipAuthorization(storeId: identity.storeId, evidenceRef: "owner"))
        XCTAssertEqual(repeated, deletion)
        await reopened.close()
        try await identity.close()
    }

    func testBaseRevisionCASConflictDoesNotConsumeSecondBuilderUntilPublish() async throws {
        let storeRoot = try temporaryRoot(); let indexRoot = try temporaryRoot(); let keys = IndexTestKeys()
        let identity = try IdentityStore(root: storeRoot, purpose: "identity", authorizationProvider: IndexTestAuthority(), keyProvider: keys,
                                         wallClock: IndexClock(), monotonicClock: IndexMono())
        let grant = try indexGrant(); let candidate = try await identity.createCandidate(grant)
        let backend = try FixtureIdentityBackend.system(); let result = try await identity.enroll(
            IdentityProbe(fixtureID: "fixture", vector: [1, 2]), candidate: candidate, grant: grant,
            options: EnrollmentOptions(qualityFloor: 0.8, qualityPolicyId: "q", revision: "1"), backend: backend)
        let template = try XCTUnwrap(result.templateRef)
        let index = try await IndexStore.open(root: indexRoot, identityStore: identity, keyProvider: keys,
                                              buildIndex: { _, _ in Data([1]) })
        let policy = try ThresholdPolicy(id: "identify", revision: "1", embeddingSpace: template.embeddingSpaceId,
            scoreMetric: "cosine", scoreDirection: .higherIsBetter, calibrationStatus: .verified,
            kind: .identification, threshold: 0.5, qualityFloor: 0.8, operatingPoint: "fixture", datasetRevision: "fixture", gallerySizeRange: 1...32, enrollmentRule: "one", effectiveAuthorizationEpoch: 0)
        let first = try await index.createGalleryBuilder(grant: grant, policy: policy, backend: backend)
        try await first.addTemplate(template, grant: grant)
        let base = try await first.publish()
        let left = try await index.createGalleryBuilder(baseGalleryRef: base, grant: grant, policy: policy, backend: backend)
        let right = try await index.createGalleryBuilder(baseGalleryRef: base, grant: grant, policy: policy, backend: backend)
        let leftRef = try await left.publish(); XCTAssertEqual(leftRef.id, base.id)
        do { _ = try await right.publish(); XCTFail("CAS conflict accepted") }
        catch { XCTAssertEqual((error as? IdentityError)?.code, .galleryRevisionConflict) }
        await left.close(); await right.close(); await index.close()
        try await identity.close()
    }

    func testBuildReceivesPinnedEmbeddingAndFailureDoesNotPublishRevision() async throws {
        let storeRoot = try temporaryRoot(); let indexRoot = try temporaryRoot(); let keys = IndexTestKeys()
        let identity = try IdentityStore(root: storeRoot, purpose: "identity", authorizationProvider: IndexTestAuthority(), keyProvider: keys,
                                         wallClock: IndexClock(), monotonicClock: IndexMono())
        let grant = try indexGrant(); let candidate = try await identity.createCandidate(grant)
        let backend = try FixtureIdentityBackend.system()
        let enrolled = try await identity.enroll(IdentityProbe(fixtureID: "fixture", vector: [1, 2]), candidate: candidate, grant: grant,
            options: EnrollmentOptions(qualityFloor: 0.8, qualityPolicyId: "q", revision: "1"), backend: backend)
        let template = try XCTUnwrap(enrolled.templateRef)
        let index = try await IndexStore.open(root: indexRoot, identityStore: identity, keyProvider: keys, buildIndex: { embeddings, _ in
            XCTAssertEqual(embeddings.count, 1)
            XCTAssertEqual(embeddings[0].embeddingSpace, template.embeddingSpaceId)
            throw IdentityError(.indexUnavailable)
        })
        let policy = try identificationPolicy(template)
        let builder = try await index.createGalleryBuilder(grant: grant, policy: policy, backend: backend)
        try await builder.addTemplate(template, grant: grant)
        do { _ = try await builder.publish(); XCTFail("failed build published a revision") }
        catch { XCTAssertEqual((error as? IdentityError)?.code, .indexUnavailable) }
        let current = try await index.currentGallery()
        XCTAssertNil(current)
        do { _ = try await builder.publish(); XCTFail("failed builder was reusable") }
        catch { XCTAssertEqual((error as? IdentityError)?.code, .builderClosed) }
        await index.close(); try await identity.close()
    }

    func testDeleteRequiresIdentityStoreOwnershipBeforeTombstoning() async throws {
        let storeRoot = try temporaryRoot(); let indexRoot = try temporaryRoot(); let keys = IndexTestKeys(); let authority = IndexTestAuthority()
        let identity = try IdentityStore(root: storeRoot, purpose: "identity", authorizationProvider: authority, keyProvider: keys,
            wallClock: IndexClock(), monotonicClock: IndexMono())
        let grant = try indexGrant(); let candidate = try await identity.createCandidate(grant); let backend = try FixtureIdentityBackend.system()
        let enrolled = try await identity.enroll(IdentityProbe(fixtureID: "fixture", vector: [1, 2]), candidate: candidate, grant: grant,
            options: EnrollmentOptions(qualityFloor: 0.8, qualityPolicyId: "q", revision: "1"), backend: backend)
        let template = try XCTUnwrap(enrolled.templateRef)
        let index = try await IndexStore.open(root: indexRoot, identityStore: identity, keyProvider: keys, buildIndex: { _, _ in Data([1]) })
        let builder = try await index.createGalleryBuilder(grant: grant, policy: try identificationPolicy(template), backend: backend)
        try await builder.addTemplate(template, grant: grant); let published = try await builder.publish()
        authority.rejectOwnership = true
        do { _ = try await index.deleteGallery(published, ownership: try OwnershipAuthorization(storeId: identity.storeId, evidenceRef: "owner")); XCTFail("ownership denial tombstoned gallery") }
        catch { XCTAssertEqual((error as? IdentityError)?.code, .authorizationRequired) }
        let surviving = try await index.snapshotSummary(published)
        XCTAssertEqual(surviving.ref, published)
        await index.close(); try await identity.close()
    }

    func testDeleteStopsExistingReadLeaseButPreservesSharedTemplate() async throws {
        let context = try await context()
        let builder = try await context.index.createGalleryBuilder(grant: context.grant, policy: context.policy)
        try await builder.addTemplate(context.template, grant: context.grant)
        let ref = try await builder.publish()
        let lease = try await context.index.acquireIndexReadLease(ref, grant: context.grant)
        _ = try await context.index.deleteGallery(ref, ownership: context.owner)
        XCTAssertThrowsError(try lease.snapshot()) { XCTAssertEqual(($0 as? IdentityError)?.code, .authorizationRevoked) }
        let retained = try await context.identity.acquireTemplateLease(context.template, grant: context.grant,
            scope: .verification, embeddingSpace: context.template.embeddingSpaceId)
        XCTAssertEqual(try retained.embedding().embeddingSpace, context.template.embeddingSpaceId)
        await retained.close(); await lease.close(); await context.index.close(); try await context.identity.close()
    }

    func testDeleteCommitFailureDoesNotCacheAnUncommittedReceipt() async throws {
        let context = try await context()
        let builder = try await context.index.createGalleryBuilder(grant: context.grant, policy: context.policy)
        try await builder.addTemplate(context.template, grant: context.grant)
        let ref = try await builder.publish()
        context.keys.denied = true
        do { _ = try await context.index.deleteGallery(ref, ownership: context.owner); XCTFail("failed commit returned receipt") }
        catch { XCTAssertEqual((error as? IdentityError)?.code, .reEnrollmentRequired) }
        context.keys.denied = false
        do { _ = try await context.index.deleteGallery(ref, ownership: context.owner); XCTFail("cached uncommitted receipt") }
        catch { XCTAssertEqual((error as? IdentityError)?.code, .closed) }
        await context.index.close(); try await context.identity.close()
    }

    func testDeletionCommitsBeforeAnInProgressChildIndexBuildReturns() async throws {
        let entered = expectation(description: "child build entered")
        let deleted = expectation(description: "logical deletion committed while build blocked")
        let gate = IndexBuildGate(entered: entered)
        let context = try await context(buildIndex: { _, _ in try gate.build() })
        let baseBuilder = try await context.index.createGalleryBuilder(grant: context.grant, policy: context.policy)
        try await baseBuilder.addTemplate(context.template, grant: context.grant)
        let base = try await baseBuilder.publish()
        let child = try await context.index.createGalleryBuilder(baseGalleryRef: base, grant: context.grant, policy: context.policy)
        let publication = Task { try await child.publish() }
        await fulfillment(of: [entered], timeout: 2)
        let deletion = Task { let receipt = try await context.index.deleteGallery(base, ownership: context.owner); deleted.fulfill(); return receipt }
        await fulfillment(of: [deleted], timeout: 1)
        let receipt = try await deletion.value
        let pending = try await context.index.awaitDeletion(receipt)
        XCTAssertEqual(pending, .purgePending, "native child build still owns derived work")
        gate.release()
        do { _ = try await publication.value; XCTFail("deleted child build was published") }
        catch { XCTAssertTrue([IdentityErrorCode.authorizationRevoked, .galleryRevisionGone, .cancelled].contains((error as? IdentityError)?.code ?? .invalidInput)) }
        let purged = try await context.index.awaitDeletion(receipt); XCTAssertEqual(purged, .purged)
        await context.index.close(); try await context.identity.close()
    }

    func testCallerCancellationSuppressesPublicationAfterTheBuildReturns() async throws {
        let entered = expectation(description: "child build entered")
        let gate = IndexBuildGate(entered: entered)
        let context = try await context(buildIndex: { _, _ in try gate.build() })
        let baseBuilder = try await context.index.createGalleryBuilder(grant: context.grant, policy: context.policy)
        try await baseBuilder.addTemplate(context.template, grant: context.grant); let base = try await baseBuilder.publish()
        let child = try await context.index.createGalleryBuilder(baseGalleryRef: base, grant: context.grant, policy: context.policy)
        let publication = Task { try await child.publish() }
        await fulfillment(of: [entered], timeout: 2)
        publication.cancel(); gate.release()
        do { _ = try await publication.value; XCTFail("caller cancellation published a revision") }
        catch { XCTAssertEqual((error as? IdentityError)?.code, .cancelled) }
        let head = try await context.index.currentGallery(); XCTAssertEqual(head, base)
        await context.index.close(); try await context.identity.close()
    }

    func testCloseSignalsExistingLeaseAndWaitsForItsRelease() async throws {
        let context = try await context()
        let builder = try await context.index.createGalleryBuilder(grant: context.grant, policy: context.policy)
        try await builder.addTemplate(context.template, grant: context.grant); let ref = try await builder.publish()
        let lease = try await context.index.acquireIndexReadLease(ref, grant: context.grant)
        let stopped = expectation(description: "native index read stopped")
        let registration = lease.registerStopHandler { stopped.fulfill() }
        let closing = Task { await context.index.close() }
        await fulfillment(of: [stopped], timeout: 1)
        XCTAssertThrowsError(try lease.snapshot()) { XCTAssertEqual(($0 as? IdentityError)?.code, .closed) }
        await lease.close(); await closing.value; registration.close(); try await context.identity.close()
    }

    func testReleasingDeletedLineagePurgesItWhileOtherLineageIsStillLeased() async throws {
        let context = try await context()
        var refs: [GalleryRef] = []
        for _ in 0..<2 {
            let builder = try await context.index.createGalleryBuilder(grant: context.grant, policy: context.policy)
            try await builder.addTemplate(context.template, grant: context.grant); refs.append(try await builder.publish())
        }
        let first = try await context.index.acquireIndexReadLease(refs[0], grant: context.grant)
        let other = try await context.index.acquireIndexReadLease(refs[1], grant: context.grant)
        let receipt = try await context.index.deleteGallery(refs[0], ownership: context.owner)
        await first.close()
        let status = try await context.index.awaitDeletion(receipt); XCTAssertEqual(status, .purged)
        XCTAssertEqual(try other.snapshot().ref, refs[1])
        await other.close(); await context.index.close(); try await context.identity.close()
    }

    func testBuilderRejectsSecondWriterWhileTemplateAdmissionIsSuspended() async throws {
        let context = try await context()
        let builder = try await context.index.createGalleryBuilder(grant: context.grant, policy: context.policy)
        let entered = expectation(description: "member authorization entered")
        let release = DispatchSemaphore(value: 0)
        context.authority.onNextEpoch { entered.fulfill(); _ = release.wait(timeout: .now() + 3) }
        let addition = Task { try await builder.addTemplate(context.template, grant: context.grant) }
        await fulfillment(of: [entered], timeout: 1)
        do { _ = try await builder.publish(); XCTFail("second writer accepted") }
        catch { XCTAssertEqual((error as? IdentityError)?.code, .busy) }
        release.signal(); try await addition.value
        _ = try await builder.publish()
        await context.index.close(); try await context.identity.close()
    }

    func testEveryConcurrentCloseWaitsUntilTheReadLeaseIsReleased() async throws {
        let context = try await context()
        let builder = try await context.index.createGalleryBuilder(grant: context.grant, policy: context.policy)
        try await builder.addTemplate(context.template, grant: context.grant); let ref = try await builder.publish()
        let lease = try await context.index.acquireIndexReadLease(ref, grant: context.grant)
        let stopped = expectation(description: "close admission")
        let registration = lease.registerStopHandler { stopped.fulfill() }
        let first = Task { await context.index.close() }
        await fulfillment(of: [stopped], timeout: 1)
        let secondReturned = expectation(description: "second close still draining")
        secondReturned.isInverted = true
        let second = Task { await context.index.close(); secondReturned.fulfill() }
        await fulfillment(of: [secondReturned], timeout: 0.05)
        await lease.close(); await first.value; await second.value
        registration.close(); try await context.identity.close()
    }

    func testNativeStopCallbackCanReenterCloseWithoutHoldingTheIndexActor() async throws {
        let context = try await context()
        let builder = try await context.index.createGalleryBuilder(grant: context.grant, policy: context.policy)
        try await builder.addTemplate(context.template, grant: context.grant); let ref = try await builder.publish()
        let lease = try await context.index.acquireIndexReadLease(ref, grant: context.grant)
        let stopped = expectation(description: "callback returned")
        let registration = lease.registerStopHandler {
            let returned = DispatchSemaphore(value: 0)
            Task { await context.index.close(); returned.signal() }
            XCTAssertEqual(returned.wait(timeout: .now() + 0.5), .success)
            stopped.fulfill()
        }
        let closing = Task { await context.index.close() }
        await fulfillment(of: [stopped], timeout: 2)
        await lease.close(); await closing.value; registration.close(); try await context.identity.close()
    }

    func testReadLeaseRetainsStoreUntilItsIdentityTicketIsConsumed() async throws {
        let retained = WeakIndexStore()
        func acquire() async throws -> (IndexReadLease, IdentityStore) {
            let context = try await context()
            retained.value = context.index
            let builder = try await context.index.createGalleryBuilder(grant: context.grant, policy: context.policy)
            try await builder.addTemplate(context.template, grant: context.grant); let ref = try await builder.publish()
            return (try await context.index.acquireIndexReadLease(ref, grant: context.grant), context.identity)
        }
        let (lease, identity) = try await acquire()
        XCTAssertNotNil(retained.value, "lease lost its store before consuming IdentityStore ticket")
        await lease.close()
        // The failed implementation leaks a ticket when the weak store is nil;
        // avoid hanging the entire test process after that assertion.
        if let index = retained.value { await index.close(); try await identity.close() }
    }

    func testCloseReleasesTheCachedDerivedPayloadWhileStoreRemainsRetained() async throws {
        let freed = expectation(description: "derived payload released")
        let context = try await context(buildIndex: { _, _ in
            let pointer = UnsafeMutableRawPointer.allocate(byteCount: 64, alignment: 1)
            pointer.initializeMemory(as: UInt8.self, repeating: 1, count: 64)
            return Data(bytesNoCopy: pointer, count: 64, deallocator: .custom { pointer, _ in
                pointer.deallocate(); freed.fulfill()
            })
        })
        let builder = try await context.index.createGalleryBuilder(grant: context.grant, policy: context.policy)
        try await builder.addTemplate(context.template, grant: context.grant)
        _ = try await builder.publish()
        await context.index.close()
        await fulfillment(of: [freed], timeout: 0.2)
        try await context.identity.close()
    }

    func testPreCancelledPublicationNeverEntersTheIndexBackend() async throws {
        let built = expectation(description: "cancelled build must not start"); built.isInverted = true
        let context = try await context(buildIndex: { _, _ in built.fulfill(); return Data([1]) })
        let builder = try await context.index.createGalleryBuilder(grant: context.grant, policy: context.policy)
        try await builder.addTemplate(context.template, grant: context.grant)
        let publishing = Task {
            withUnsafeCurrentTask { $0?.cancel() }
            return try await builder.publish()
        }
        do { _ = try await publishing.value; XCTFail("pre-cancelled publication succeeded") }
        catch { XCTAssertEqual((error as? IdentityError)?.code, .cancelled) }
        await fulfillment(of: [built], timeout: 0.05)
        await context.index.close(); try await context.identity.close()
    }

    func testNewBuilderCanExplicitlyRemoveMultipleRevokedMembers() async throws {
        let context = try await context()
        let operation = try AuthorizationGrant(grantId: "operation", revocationDomainId: "operations", scope: [.identification], purpose: "identity", issuedAtMillis: 0, expiresAtMillis: nil, authorizationEpoch: 0, evidenceRef: "audit")
        let secondGrant = try AuthorizationGrant(grantId: "second", revocationDomainId: "second-domain", scope: context.grant.scope, purpose: "identity", issuedAtMillis: 0, expiresAtMillis: nil, authorizationEpoch: 0, evidenceRef: "audit")
        let thirdGrant = try AuthorizationGrant(grantId: "third", revocationDomainId: "third-domain", scope: context.grant.scope, purpose: "identity", issuedAtMillis: 0, expiresAtMillis: nil, authorizationEpoch: 0, evidenceRef: "audit")
        func enroll(_ grant: AuthorizationGrant) async throws -> TemplateRef {
            let candidate = try await context.identity.createCandidate(grant)
            let result = try await context.identity.enroll(IdentityProbe(fixtureID: "fixture", vector: [1, 2]), candidate: candidate, grant: grant,
                options: EnrollmentOptions(qualityFloor: 0.8, qualityPolicyId: "q", revision: "1"), backend: FixtureIdentityBackend.system())
            return try XCTUnwrap(result.templateRef)
        }
        let second = try await enroll(secondGrant); let third = try await enroll(thirdGrant)
        let builder = try await context.index.createGalleryBuilder(grant: operation, policy: context.policy)
        try await builder.addTemplate(context.template, grant: context.grant)
        try await builder.addTemplate(second, grant: secondGrant); try await builder.addTemplate(third, grant: thirdGrant)
        let base = try await builder.publish()
        _ = try await context.identity.revokeGrant(context.grant.grantId, ownership: context.owner)
        _ = try await context.identity.revokeGrant(secondGrant.grantId, ownership: context.owner)
        let unsafe = try await context.index.createGalleryBuilder(baseGalleryRef: base, grant: operation, policy: context.policy)
        do { _ = try await unsafe.publish(); XCTFail("retained revoked members were published") } catch {}
        do { _ = try await unsafe.publish(); XCTFail("failed builder was reused") }
        catch { XCTAssertEqual((error as? IdentityError)?.code, .builderClosed) }
        let cleanup: GalleryBuilder
        do { cleanup = try await context.index.createGalleryBuilder(baseGalleryRef: base, grant: operation, policy: context.policy) }
        catch { await context.index.close(); try await context.identity.close(); throw error }
        try await cleanup.removeTemplate(context.template, grant: operation); try await cleanup.removeTemplate(second, grant: operation)
        let revision = try await cleanup.publish()
        let lease = try await context.index.acquireIndexReadLease(revision, grant: operation)
        XCTAssertEqual(try lease.snapshot().members.map(\.ref), [third]); await lease.close()
        do { _ = try await context.index.acquireIndexReadLease(base, grant: operation); XCTFail("old revoked snapshot was filtered") } catch {}
        await context.index.close(); try await context.identity.close()
    }

    func testNewRevisionCanUpgradeVerifiedPolicyAndKeepOldPolicyImmutable() async throws {
        let context = try await context()
        let builder = try await context.index.createGalleryBuilder(grant: context.grant, policy: context.policy)
        try await builder.addTemplate(context.template, grant: context.grant); let base = try await builder.publish()
        let upgraded = try identificationPolicy(context.template, revision: "2")
        let next: GalleryRef
        do { next = try await context.index.createGalleryBuilder(baseGalleryRef: base, grant: context.grant, policy: upgraded).publish() }
        catch { await context.index.close(); try await context.identity.close(); throw error }
        let first = try await context.index.acquireIndexReadLease(base, grant: context.grant)
        let second = try await context.index.acquireIndexReadLease(next, grant: context.grant)
        XCTAssertEqual(try first.snapshot().policy.revision, "1"); XCTAssertEqual(try second.snapshot().policy.revision, "2")
        await first.close(); await second.close(); await context.index.close(); try await context.identity.close()
    }

    func testNativeBuildReceivesStopOnCloseAndTheWriterDrains() async throws {
        let entered = expectation(description: "native build entered")
        let release = DispatchSemaphore(value: 0)
        let context = try await context(buildIndex: { _, signal in
            let registration = signal.registerStopHandler { release.signal() }
            defer { registration.close() }
            entered.fulfill()
            guard release.wait(timeout: .now() + 3) == .success else { throw IdentityError(.indexUnavailable) }
            try signal.check(); return Data([1])
        })
        let builder = try await context.index.createGalleryBuilder(grant: context.grant, policy: context.policy)
        try await builder.addTemplate(context.template, grant: context.grant)
        let publishing = Task { try await builder.publish() }
        await fulfillment(of: [entered], timeout: 1)
        let closing = Task { await context.index.close() }
        do { _ = try await publishing.value; XCTFail("closed native build published") }
        catch { XCTAssertEqual((error as? IdentityError)?.code, .closed) }
        await closing.value; try await context.identity.close()
    }

    func testReadLeaseRetainsSnapshotOperationGrantAcrossQueryGrantChanges() async throws {
        let context = try await context()
        let operation = try AuthorizationGrant(grantId: "operation-read", revocationDomainId: "operation-domain", scope: [.identification], purpose: "identity", issuedAtMillis: 0, expiresAtMillis: nil, authorizationEpoch: 0, evidenceRef: "audit")
        let query = try AuthorizationGrant(grantId: "query-read", revocationDomainId: "query-domain", scope: [.identification], purpose: "identity", issuedAtMillis: 0, expiresAtMillis: nil, authorizationEpoch: 0, evidenceRef: "audit")
        let builder = try await context.index.createGalleryBuilder(grant: operation, policy: context.policy)
        try await builder.addTemplate(context.template, grant: context.grant); let ref = try await builder.publish()
        let lease = try await context.index.acquireIndexReadLease(ref, grant: query)
        _ = try await context.identity.revokeGrant(operation.grantId, ownership: context.owner)
        do { _ = try lease.snapshot(); XCTFail("revoked snapshot operation remained readable") }
        catch { XCTAssertEqual((error as? IdentityError)?.code, .authorizationRevoked) }
        do { _ = try await context.index.acquireIndexReadLease(ref, grant: query); XCTFail("new query grant bypassed snapshot operation revoke") }
        catch { XCTAssertEqual((error as? IdentityError)?.code, .authorizationRevoked) }
        await lease.close(); await context.index.close(); try await context.identity.close()
    }

    func testReopenedRevisionCanBeExplicitlyRebuiltWithoutChangingItsReference() async throws {
        let context = try await context()
        let builder = try await context.index.createGalleryBuilder(grant: context.grant, policy: context.policy)
        try await builder.addTemplate(context.template, grant: context.grant); let ref = try await builder.publish()
        await context.index.close()
        let reopened = try await IndexStore.open(root: context.indexRoot, identityStore: context.identity, keyProvider: context.keys,
            buildIndex: { _, signal in try signal.check(); return Data([9]) })
        do { _ = try await reopened.acquireIndexReadLease(ref, grant: context.grant); XCTFail("recovered cache unexpectedly existed") }
        catch { XCTAssertEqual((error as? IdentityError)?.code, .rebuildRequired) }
        let rebuilt = try await reopened.rebuildIndex(ref, grant: context.grant); XCTAssertEqual(rebuilt, ref)
        let lease = try await reopened.acquireIndexReadLease(ref, grant: context.grant); XCTAssertEqual(try lease.snapshot().ref, ref)
        await lease.close(); await reopened.close(); try await context.identity.close()
    }

    func testReadLeasePinsDerivedPayloadAcrossRebuildAndClearsOnRelease() async throws {
        let counter = IndexBuildCounter()
        let context = try await context(buildIndex: { _, _ in Data([counter.next()]) })
        let builder = try await context.index.createGalleryBuilder(grant: context.grant, policy: context.policy)
        try await builder.addTemplate(context.template, grant: context.grant); let ref = try await builder.publish()
        let old = try await context.index.acquireIndexReadLease(ref, grant: context.grant)
        let rebuilt = try await context.index.rebuildIndex(ref, grant: context.grant); XCTAssertEqual(rebuilt, ref)
        let current = try await context.index.acquireIndexReadLease(ref, grant: context.grant)
        XCTAssertEqual(try old.indexData(), Data([1])); XCTAssertEqual(try current.indexData(), Data([2]))
        await old.close(); XCTAssertThrowsError(try old.indexData()) { XCTAssertEqual(($0 as? IdentityError)?.code, .closed) }
        await current.close(); await context.index.close(); try await context.identity.close()
    }

    func testFailedRebuildPreservesPreviouslyQueryableDerivedPayload() async throws {
        let counter = IndexBuildCounter()
        let context = try await context(buildIndex: { _, _ in
            if counter.next() > 1 { throw IdentityError(.indexUnavailable) }
            return Data([7])
        })
        let builder = try await context.index.createGalleryBuilder(grant: context.grant, policy: context.policy)
        try await builder.addTemplate(context.template, grant: context.grant); let ref = try await builder.publish()
        do { _ = try await context.index.rebuildIndex(ref, grant: context.grant); XCTFail("failed rebuild succeeded") }
        catch { XCTAssertEqual((error as? IdentityError)?.code, .indexUnavailable) }
        let lease = try await context.index.acquireIndexReadLease(ref, grant: context.grant)
        XCTAssertEqual(try lease.indexData(), Data([7]))
        await lease.close(); await context.index.close(); try await context.identity.close()
    }

    func testDeletionStopsRebuildAndConcurrentRebuildIsBusy() async throws {
        let counter = IndexBuildCounter(); let entered = expectation(description: "rebuild entered")
        let release = DispatchSemaphore(value: 0)
        let context = try await context(buildIndex: { _, signal in
            if counter.next() > 1 {
                let registration = signal.registerStopHandler { release.signal() }; defer { registration.close() }
                entered.fulfill()
                guard release.wait(timeout: .now() + 3) == .success else { throw IdentityError(.indexUnavailable) }
                try signal.check()
            }
            return Data([1])
        })
        let builder = try await context.index.createGalleryBuilder(grant: context.grant, policy: context.policy)
        try await builder.addTemplate(context.template, grant: context.grant); let ref = try await builder.publish()
        let rebuilding = Task { try await context.index.rebuildIndex(ref, grant: context.grant) }
        await fulfillment(of: [entered], timeout: 1)
        do { _ = try await context.index.rebuildIndex(ref, grant: context.grant); XCTFail("second rebuild accepted") }
        catch { XCTAssertEqual((error as? IdentityError)?.code, .busy) }
        _ = try await context.index.deleteGallery(ref, ownership: context.owner)
        do { _ = try await rebuilding.value; XCTFail("deleted rebuild published") }
        catch { XCTAssertEqual((error as? IdentityError)?.code, .authorizationRevoked) }
        do { _ = try await context.index.acquireIndexReadLease(ref, grant: context.grant); XCTFail("deleted revision revived") }
        catch { XCTAssertEqual((error as? IdentityError)?.code, .galleryRevisionGone) }
        await context.index.close(); try await context.identity.close()
    }

    func testRebuildChecksRevokedSnapshotOriginBeforeEnteringBackend() async throws {
        let context = try await context()
        let operation = try AuthorizationGrant(grantId: "operation-rebuild", revocationDomainId: "operation-rebuild-domain", scope: [.identification], purpose: "identity", issuedAtMillis: 0, expiresAtMillis: nil, authorizationEpoch: 0, evidenceRef: "audit")
        let builder = try await context.index.createGalleryBuilder(grant: operation, policy: context.policy)
        try await builder.addTemplate(context.template, grant: context.grant); let ref = try await builder.publish()
        await context.index.close(); _ = try await context.identity.revokeGrant(operation.grantId, ownership: context.owner)
        let built = expectation(description: "revoked rebuild must not enter backend"); built.isInverted = true
        let reopened = try await IndexStore.open(root: context.indexRoot, identityStore: context.identity, keyProvider: context.keys,
            buildIndex: { _, _ in built.fulfill(); return Data([1]) })
        do { _ = try await reopened.rebuildIndex(ref, grant: context.grant); XCTFail("revoked origin rebuild accepted") }
        catch { XCTAssertEqual((error as? IdentityError)?.code, .authorizationRevoked) }
        await fulfillment(of: [built], timeout: 0.05)
        await reopened.close(); try await context.identity.close()
    }

    func testPurgeFailureRemainsObservableAndReopenRetriesCommittedDeletion() async throws {
        let context = try await context()
        let builder = try await context.index.createGalleryBuilder(grant: context.grant, policy: context.policy)
        try await builder.addTemplate(context.template, grant: context.grant)
        let ref = try await builder.publish()
        let lease = try await context.index.acquireIndexReadLease(ref, grant: context.grant)
        let receipt = try await context.index.deleteGallery(ref, ownership: context.owner)
        context.keys.denied = true
        await lease.close()
        let failed = try await context.index.awaitDeletion(receipt)
        XCTAssertEqual(failed, .purgeFailed)
        let repeated = try await context.index.deleteGallery(ref, ownership: context.owner)
        XCTAssertEqual(repeated, receipt)
        context.keys.denied = false
        do {
            _ = try await IndexStore.open(root: context.indexRoot, identityStore: context.identity, keyProvider: context.keys, buildIndex: { _, _ in Data([1]) })
            XCTFail("failed cleanup released writer before close")
        } catch { XCTAssertEqual((error as? IdentityError)?.code, .busy) }
        await context.index.close()
        let recovered = try await IndexStore.open(root: context.indexRoot, identityStore: context.identity, keyProvider: context.keys, buildIndex: { _, _ in Data([1]) })
        let purged = try await recovered.awaitDeletion(receipt)
        XCTAssertEqual(purged, .purged)
        do { _ = try await recovered.acquireIndexReadLease(ref, grant: context.grant); XCTFail("recovered deleted gallery became readable") }
        catch { XCTAssertEqual((error as? IdentityError)?.code, .galleryRevisionGone) }
        await recovered.close(); try await context.identity.close()
    }

    func testCloseDuringFinalCatalogCommitDrainsPublicationAndReleasesItsPayload() async throws {
        let committing = expectation(description: "final catalog commit entered")
        let stopped = expectation(description: "close admitted during final catalog commit")
        let freed = expectation(description: "late published payload released by close")
        let closeReturned = expectation(description: "close must wait for final publication")
        closeReturned.isInverted = true
        let release = DispatchSemaphore(value: 0)
        let keys = IndexTestKeys()
        let context = try await context(keys: keys, buildIndex: { _, signal in
            // Keep the registration alive through the synchronous commit gate.
            let registration = signal.registerStopHandler { stopped.fulfill() }
            keys.onNextAccess {
                defer { registration.close() }
                committing.fulfill()
                XCTAssertEqual(release.wait(timeout: .now() + 5), .success)
            }
            let pointer = UnsafeMutableRawPointer.allocate(byteCount: 64, alignment: 1)
            pointer.initializeMemory(as: UInt8.self, repeating: 1, count: 64)
            return Data(bytesNoCopy: pointer, count: 64, deallocator: .custom { pointer, _ in
                pointer.deallocate(); freed.fulfill()
            })
        })
        let builder = try await context.index.createGalleryBuilder(grant: context.grant, policy: context.policy)
        try await builder.addTemplate(context.template, grant: context.grant)
        let publishing = Task { try await builder.publish() }
        await fulfillment(of: [committing], timeout: 2)
        let closing = Task { await context.index.close(); closeReturned.fulfill() }
        await fulfillment(of: [stopped], timeout: 2)
        await fulfillment(of: [closeReturned], timeout: 0.05)
        do {
            _ = try await IndexStore.open(root: context.indexRoot, identityStore: context.identity, keyProvider: keys, buildIndex: { _, _ in Data([1]) })
            XCTFail("close released writer while final commit was suspended")
        } catch { XCTAssertEqual((error as? IdentityError)?.code, .busy) }
        release.signal()
        let ref = try await publishing.value
        await closing.value
        await fulfillment(of: [freed], timeout: 1)
        // The CAS already entered its non-suspending authority window. Closing
        // drains that publication, then discards the process-local cache.
        let reopened = try await IndexStore.open(root: context.indexRoot, identityStore: context.identity, keyProvider: keys, buildIndex: { _, _ in Data([9]) })
        let restored = try await reopened.snapshotSummary(ref)
        XCTAssertEqual(restored.ref, ref)
        do { _ = try await reopened.acquireIndexReadLease(ref, grant: context.grant); XCTFail("cold reopen retained process-local payload") }
        catch { XCTAssertEqual((error as? IdentityError)?.code, .rebuildRequired) }
        await reopened.close(); try await context.identity.close()
    }

    func testReopenRecoveryFaultPreservesEveryReceiptAndUnrelatedLineage() async throws {
        // Two successful reads open the journal. Two more key calls commit
        // the marker; fail at either that marker or the subsequent removal.
        for successfulCalls in [2, 4] {
            let context = try await context()
            var refs: [GalleryRef] = []
            for _ in 0..<3 {
                let builder = try await context.index.createGalleryBuilder(grant: context.grant, policy: context.policy)
                try await builder.addTemplate(context.template, grant: context.grant)
                refs.append(try await builder.publish())
            }
            let first = try await context.index.acquireIndexReadLease(refs[0], grant: context.grant)
            let second = try await context.index.acquireIndexReadLease(refs[1], grant: context.grant)
            let surviving = try await context.index.acquireIndexReadLease(refs[2], grant: context.grant)
            let firstReceipt = try await context.index.deleteGallery(refs[0], ownership: context.owner)
            let secondReceipt = try await context.index.deleteGallery(refs[1], ownership: context.owner)
            context.keys.denied = true
            await first.close(); await second.close()
            XCTAssertEqual(try surviving.indexData(), Data([1]), "unrelated leased payload lost on catalog retirement")
            XCTAssertEqual(try surviving.snapshot().ref, refs[2])
            context.keys.denied = false
            await surviving.close(); await context.index.close()

            context.keys.failAfterKeyCalls(successfulCalls)
            let recovered = try await IndexStore.open(root: context.indexRoot, identityStore: context.identity,
                keyProvider: context.keys, buildIndex: { _, _ in Data([1]) })
            let ordered = [firstReceipt, secondReceipt].sorted { $0.galleryId! < $1.galleryId! }
            let failed = try await recovered.awaitDeletion(ordered[0])
            let pending = try await recovered.awaitDeletion(ordered[1])
            XCTAssertEqual(failed, .purgeFailed)
            XCTAssertEqual(pending, .purgePending)
            await recovered.close()

            let catalog = try GalleryCatalog(root: context.indexRoot, identityStoreId: context.identity.storeId, keyProvider: context.keys)
            XCTAssertEqual(try catalog.deletionStatus(lineageId: ordered[0].galleryId!), successfulCalls == 4 ? .purgeFailed : .purgePending)
            XCTAssertEqual(try catalog.deletionStatus(lineageId: ordered[1].galleryId!), .purgePending)
            XCTAssertEqual(try catalog.snapshot(refs[2]).ref, refs[2])
            try catalog.close()

            let retried = try await IndexStore.open(root: context.indexRoot, identityStore: context.identity,
                keyProvider: context.keys, buildIndex: { _, _ in Data([9]) })
            for receipt in ordered {
                let status = try await retried.awaitDeletion(receipt)
                XCTAssertEqual(status, .purged)
            }
            for ref in refs.prefix(2) {
                do { _ = try await retried.acquireIndexReadLease(ref, grant: context.grant); XCTFail("deleted lineage resurrected after recovery") }
                catch { XCTAssertEqual((error as? IdentityError)?.code, .galleryRevisionGone) }
            }
            let rebuilt = try await retried.rebuildIndex(refs[2], grant: context.grant)
            XCTAssertEqual(rebuilt, refs[2])
            let readable = try await retried.acquireIndexReadLease(refs[2], grant: context.grant)
            XCTAssertEqual(try readable.indexData(), Data([9]))
            await readable.close(); await retried.close(); try await context.identity.close()
        }
    }

    func testDeletionDeadlineReturnsPendingWithoutUndoingDeletion() async throws {
        let clock = IndexWaitClock()
        let context = try await context(monotonicClock: clock)
        let builder = try await context.index.createGalleryBuilder(grant: context.grant, policy: context.policy)
        try await builder.addTemplate(context.template, grant: context.grant)
        let ref = try await builder.publish()
        let lease = try await context.index.acquireIndexReadLease(ref, grant: context.grant)
        let receipt = try await context.index.deleteGallery(ref, ownership: context.owner)
        let deadline = try IdentityDeadline(clock: clock, durationNanos: 1)
        clock.advance()
        let journal = context.indexRoot.appendingPathComponent("identity-journal-index.bin")
        let committed = try Data(contentsOf: journal)
        let status = try await context.index.awaitDeletion(receipt, deadline: deadline)
        XCTAssertEqual(status, .purgePending)
        XCTAssertEqual(try Data(contentsOf: journal), committed, "observation performed cleanup I/O")
        XCTAssertThrowsError(try lease.snapshot()) { XCTAssertEqual(($0 as? IdentityError)?.code, .authorizationRevoked) }
        await lease.close()
        let final = try await context.index.awaitDeletion(receipt, deadline: deadline)
        XCTAssertEqual(final, .purged)
        await context.index.close(); try await context.identity.close()
    }

    func testDeletionWaitYieldsSoReadLeaseCanFinish() async throws {
        let clock = IndexWaitClock()
        let context = try await context(monotonicClock: clock)
        let builder = try await context.index.createGalleryBuilder(grant: context.grant, policy: context.policy)
        try await builder.addTemplate(context.template, grant: context.grant)
        let ref = try await builder.publish()
        let lease = try await context.index.acquireIndexReadLease(ref, grant: context.grant)
        let receipt = try await context.index.deleteGallery(ref, ownership: context.owner)
        let deadline = try IdentityDeadline(clock: clock, durationNanos: 1_000_000_000)
        let observing = expectation(description: "deadline read while waiting")
        clock.onNextRead { observing.fulfill() }
        let waiting = Task { try await context.index.awaitDeletion(receipt, deadline: deadline) }
        await fulfillment(of: [observing], timeout: 1)
        await lease.close()
        let status = try await waiting.value
        XCTAssertEqual(status, .purged)
        await context.index.close(); try await context.identity.close()
    }

    func testCancelledDeletionWaitPreservesCommittedReceipt() async throws {
        let clock = IndexWaitClock()
        let context = try await context(monotonicClock: clock)
        let builder = try await context.index.createGalleryBuilder(grant: context.grant, policy: context.policy)
        try await builder.addTemplate(context.template, grant: context.grant)
        let ref = try await builder.publish()
        let lease = try await context.index.acquireIndexReadLease(ref, grant: context.grant)
        let receipt = try await context.index.deleteGallery(ref, ownership: context.owner)
        let deadline = try IdentityDeadline(clock: clock, durationNanos: 1_000_000_000)
        let signal = IdentityStopSignal(); signal.requestStop(.cancelled)
        do { _ = try await context.index.awaitDeletion(receipt, deadline: deadline, stopSignal: signal); XCTFail("cancelled wait returned") }
        catch { XCTAssertEqual((error as? IdentityError)?.code, .cancelled) }
        let observing = expectation(description: "task entered wait")
        clock.onNextRead { observing.fulfill() }
        let waiting = Task { try await context.index.awaitDeletion(receipt, deadline: deadline) }
        await fulfillment(of: [observing], timeout: 1)
        waiting.cancel()
        do { _ = try await waiting.value; XCTFail("task cancellation ignored") }
        catch { XCTAssertEqual((error as? IdentityError)?.code, .cancelled) }
        let repeated = try await context.index.deleteGallery(ref, ownership: context.owner)
        XCTAssertEqual(repeated, receipt)
        let pending = try await context.index.awaitDeletion(receipt)
        XCTAssertEqual(pending, .purgePending)
        await lease.close(); await context.index.close(); try await context.identity.close()
    }

    func testDeletionObservationRejectsClosedStore() async throws {
        let context = try await context()
        let builder = try await context.index.createGalleryBuilder(grant: context.grant, policy: context.policy)
        try await builder.addTemplate(context.template, grant: context.grant)
        let ref = try await builder.publish()
        let receipt = try await context.index.deleteGallery(ref, ownership: context.owner)
        await context.index.close()
        do { _ = try await context.index.awaitDeletion(receipt); XCTFail("closed store returned status") }
        catch { XCTAssertEqual((error as? IdentityError)?.code, .closed) }
        try await context.identity.close()
    }

    func testReadResultConsumesOriginalTicketOnceAndKeepsPayloadPinnedUntilClose() async throws {
        let context = try await context()
        let builder = try await context.index.createGalleryBuilder(grant: context.grant, policy: context.policy)
        try await builder.addTemplate(context.template, grant: context.grant)
        let ref = try await builder.publish()
        let lease = try await context.index.acquireIndexReadLease(ref, grant: context.grant)
        let value = try await context.index.consumeReadLease(lease) { "published" }
        XCTAssertEqual(value, "published")
        XCTAssertEqual(try lease.indexData(), Data([1]))
        do { _ = try await context.index.consumeReadLease(lease) { "duplicate" }; XCTFail("read ticket consumed twice") }
        catch { XCTAssertEqual((error as? IdentityError)?.code, .invalidInput) }
        let receipt = try await context.index.deleteGallery(ref, ownership: context.owner)
        let pending = try await context.index.awaitDeletion(receipt); XCTAssertEqual(pending, .purgePending)
        await lease.close()
        let purged = try await context.index.awaitDeletion(receipt); XCTAssertEqual(purged, .purged)
        XCTAssertEqual(value, "published")
        await context.index.close(); try await context.identity.close()
    }

    func testReadResultFinalGateRejectsRevokedOriginAndDeletedGallery() async throws {
        for deleteGallery in [false, true] {
            let context = try await context()
            let operation = try AuthorizationGrant(grantId: "origin", revocationDomainId: "origin-domain", scope: [.identification], purpose: "identity", issuedAtMillis: 0, expiresAtMillis: nil, authorizationEpoch: 0, evidenceRef: "fixture")
            let query = try AuthorizationGrant(grantId: "query", revocationDomainId: "query-domain", scope: [.identification], purpose: "identity", issuedAtMillis: 0, expiresAtMillis: nil, authorizationEpoch: 0, evidenceRef: "fixture")
            let builder = try await context.index.createGalleryBuilder(grant: operation, policy: context.policy)
            try await builder.addTemplate(context.template, grant: context.grant)
            let ref = try await builder.publish()
            let lease = try await context.index.acquireIndexReadLease(ref, grant: query)
            if deleteGallery { _ = try await context.index.deleteGallery(ref, ownership: context.owner) }
            else { _ = try await context.identity.revokeGrant(operation.grantId, ownership: context.owner) }
            do {
                _ = try await context.index.consumeReadLease(lease) { XCTFail("revoked read published"); return "bad" }
                XCTFail("revoked read succeeded")
            } catch { XCTAssertEqual((error as? IdentityError)?.code, .authorizationRevoked) }
            await lease.close(); await context.index.close(); try await context.identity.close()
        }
    }

    func testReadResultFinalProviderCallbackCancellationSuppressesPublication() async throws {
        let context = try await context()
        let builder = try await context.index.createGalleryBuilder(grant: context.grant, policy: context.policy)
        try await builder.addTemplate(context.template, grant: context.grant)
        let ref = try await builder.publish()
        let lease = try await context.index.acquireIndexReadLease(ref, grant: context.grant)
        context.authority.onNextEpoch { lease.requestStop(.cancelled) }
        do {
            _ = try await context.index.consumeReadLease(lease) { XCTFail("cancelled read published"); return "bad" }
            XCTFail("cancelled read succeeded")
        } catch { XCTAssertEqual((error as? IdentityError)?.code, .cancelled) }
        await lease.close(); await context.index.close(); try await context.identity.close()
    }

    func testCloseDrainsAReservedConsumeAfterTheLeaseClosesConcurrently() async throws {
        let context = try await context()
        let builder = try await context.index.createGalleryBuilder(grant: context.grant, policy: context.policy)
        try await builder.addTemplate(context.template, grant: context.grant)
        let ref = try await builder.publish()
        let lease = try await context.index.acquireIndexReadLease(ref, grant: context.grant)
        let entered = DispatchSemaphore(value: 0), release = DispatchSemaphore(value: 0), closed = DispatchSemaphore(value: 0)
        context.authority.onNextEpoch { entered.signal(); _ = release.wait(timeout: .now() + 3) }
        let consuming = Task.detached { try await context.index.consumeReadLease(lease) { "published" } }
        XCTAssertEqual(entered.wait(timeout: .now() + 2), .success)
        await lease.close()
        let closing = Task { await context.index.close(); closed.signal() }
        XCTAssertEqual(closed.wait(timeout: .now() + 0.1), .timedOut, "close returned before reserved consume drained")
        release.signal()
        do { _ = try await consuming.value; XCTFail("query published after closing store") }
        catch { XCTAssertEqual((error as? IdentityError)?.code, .closed) }
        await closing.value
        try await context.identity.close()
    }

    private func context(keys: IndexTestKeys = IndexTestKeys(), monotonicClock: any IdentityMonotonicClock = SystemIdentityMonotonicClock(), buildIndex: @escaping GalleryIndexBuilder = { _, _ in Data([1]) }) async throws -> IndexTestContext {
        let authority = IndexTestAuthority()
        let identity = try IdentityStore(root: temporaryRoot(), purpose: "identity", authorizationProvider: authority,
            keyProvider: keys, wallClock: IndexClock(), monotonicClock: IndexMono())
        let grant = try indexGrant(); let candidate = try await identity.createCandidate(grant)
        let result = try await identity.enroll(IdentityProbe(fixtureID: "fixture", vector: [1, 2]), candidate: candidate, grant: grant,
            options: EnrollmentOptions(qualityFloor: 0.8, qualityPolicyId: "q", revision: "1"), backend: FixtureIdentityBackend.system())
        let template = try XCTUnwrap(result.templateRef)
        let indexRoot = try temporaryRoot()
        let index = try await IndexStore.open(root: indexRoot, identityStore: identity, keyProvider: keys, monotonicClock: monotonicClock, buildIndex: buildIndex)
        return try IndexTestContext(index: index, indexRoot: indexRoot, identity: identity, keys: keys, authority: authority, grant: grant, template: template,
            policy: identificationPolicy(template), owner: OwnershipAuthorization(storeId: identity.storeId, evidenceRef: "owner"))
    }

    private func temporaryRoot() throws -> URL {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        addTeardownBlock { try? FileManager.default.removeItem(at: root) }
        return root
    }
}

private func identificationPolicy(_ template: TemplateRef, revision: String = "1") throws -> ThresholdPolicy {
    try ThresholdPolicy(id: "identify", revision: revision, embeddingSpace: template.embeddingSpaceId,
        scoreMetric: "cosine", scoreDirection: .higherIsBetter, calibrationStatus: .verified,
        kind: .identification, threshold: 0.5, qualityFloor: 0.8, operatingPoint: "fixture", datasetRevision: "fixture", gallerySizeRange: 1...32, enrollmentRule: "one", effectiveAuthorizationEpoch: 0)
}

private struct IndexClock: IdentityWallClock { var nowMillis: Int64 { 100 } }
private struct IndexMono: IdentityMonotonicClock { var nowNanos: Int64 { 1 } }
private final class IndexTestAuthority: IdentityAuthorizationProvider, @unchecked Sendable {
    var rejectOwnership = false
    private let lock = NSLock(); private var nextEpoch: (@Sendable () -> Void)?
    func onNextEpoch(_ callback: @escaping @Sendable () -> Void) { lock.lock(); nextEpoch = callback; lock.unlock() }
    func authoritativeEpoch(grant: AuthorizationGrant, minimumEpoch: Int64, nowMillis: Int64) throws -> Int64 {
        lock.lock(); let callback = nextEpoch; nextEpoch = nil; lock.unlock()
        callback?(); return grant.authorizationEpoch
    }
    func validateOwnership(_ authorization: OwnershipAuthorization, nowMillis: Int64) throws { if rejectOwnership { throw IdentityError(.authorizationRequired) } }
}
private final class IndexTestKeys: IdentityKeyProvider, @unchecked Sendable {
    private var values: [String: SymmetricKey] = [:]; private let lock = NSLock()
    private var nextAccess: (@Sendable () -> Void)?
    private var remainingCalls: Int?
    var denied = false
    func onNextAccess(_ action: @escaping @Sendable () -> Void) { lock.lock(); nextAccess = action; lock.unlock() }
    func failAfterKeyCalls(_ count: Int) { lock.lock(); remainingCalls = count; lock.unlock() }
    func key(id: String, createIfMissing: Bool) throws -> SymmetricKey {
        lock.lock(); let action = nextAccess; nextAccess = nil; lock.unlock()
        action?()
        lock.lock(); defer { lock.unlock() }
        if let remaining = remainingCalls {
            if remaining == 0 { remainingCalls = nil; throw IdentityError(.reEnrollmentRequired) }
            remainingCalls = remaining - 1
        }
        if denied { throw IdentityError(.reEnrollmentRequired) }
        if let value = values[id] { return value }
        guard createIfMissing else { throw IdentityError(.reEnrollmentRequired) }
        let value = SymmetricKey(size: .bits256); values[id] = value; return value
    }
    func deleteKey(id: String) throws { lock.lock(); values.removeValue(forKey: id); lock.unlock() }
}
private func indexGrant() throws -> AuthorizationGrant {
    try AuthorizationGrant(grantId: "gallery", revocationDomainId: "domain", scope: [.enrollment, .identification, .verification],
                           purpose: "identity", issuedAtMillis: 0, expiresAtMillis: nil, authorizationEpoch: 0, evidenceRef: "audit")
}

private struct IndexTestContext {
    let index: IndexStore; let indexRoot: URL; let identity: IdentityStore; let keys: IndexTestKeys; let authority: IndexTestAuthority
    let grant: AuthorizationGrant; let template: TemplateRef; let policy: ThresholdPolicy; let owner: OwnershipAuthorization
}
private final class IndexBuildGate: @unchecked Sendable {
    private let lock = NSLock(); private var count = 0
    private let entered: XCTestExpectation; private let semaphore = DispatchSemaphore(value: 0)
    init(entered: XCTestExpectation) { self.entered = entered }
    func build() throws -> Data {
        lock.lock(); count += 1; let current = count; lock.unlock()
        if current > 1 { entered.fulfill(); guard semaphore.wait(timeout: .now() + 5) == .success else { throw IdentityError(.indexUnavailable) } }
        return Data([1])
    }
    func release() { semaphore.signal() }
}

private final class WeakIndexStore { weak var value: IndexStore? }
private final class IndexBuildCounter: @unchecked Sendable {
    private let lock = NSLock(); private var value: UInt8 = 0
    func next() -> UInt8 { lock.lock(); defer { lock.unlock() }; value += 1; return value }
}

private final class IndexWaitClock: IdentityMonotonicClock, @unchecked Sendable {
    private let lock = NSLock(); private var value: Int64 = 1
    private var callback: (@Sendable () -> Void)?
    var nowNanos: Int64 {
        lock.lock(); let result = value; let action = callback; callback = nil; lock.unlock()
        action?(); return result
    }
    func advance() { lock.lock(); value += 1; lock.unlock() }
    func onNextRead(_ action: @escaping @Sendable () -> Void) { lock.lock(); callback = action; lock.unlock() }
}
