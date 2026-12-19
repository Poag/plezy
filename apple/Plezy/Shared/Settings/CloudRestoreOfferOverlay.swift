import SwiftUI
import PlezyKit

extension View {
    /// The startup offer to review a cloud backup (`AppSession.cloudRestoreOffer`): Review opens Settings, where Restore
    /// Now asks for the PIN and shows what would change; Not Now stops the offer for that copy.
    func cloudRestoreOffer(_ session: AppSession) -> some View {
        modifier(CloudRestoreOfferOverlay(session: session))
    }
}

private struct CloudRestoreOfferOverlay: ViewModifier {
    let session: AppSession
    @State private var offer: StoreObserver<CloudRestoreOffer?>

    init(session: AppSession) {
        self.session = session
        _offer = State(initialValue: StoreObserver(session.cloudRestoreOffer))
    }

    func body(content: Content) -> some View {
        content
            .confirmation(
                offer.state.map { _ in
                    Confirmation(
                        title: CloudRestoreOffer.shared.title, message: CloudRestoreOffer.shared.message,
                        confirmLabel: CloudRestoreOffer.shared.review, cancelLabel: CloudRestoreOffer.shared.later,
                        destructive: false, confirmId: "cloudbackup.offer.confirm", cancelId: "cloudbackup.offer.cancel"
                    )
                },
                onConfirm: session.reviewCloudRestoreOffer,
                onCancel: session.declineCloudRestoreOffer
            )
            .task { await offer.observe() }
    }
}
