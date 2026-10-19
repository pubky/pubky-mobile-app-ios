import Foundation

/// Why an upload step of a publish failed.
enum MediaError: Error, Equatable, Sendable {
    /// An image could not be prepared (type, size, unreadable). Nothing was uploaded for it.
    case preparation(ImagePreparationError)
    /// The owner's storage could not be resolved. Nothing was uploaded.
    case storage(HomeserverStorageResolver.Failure)
    /// A blob PUT failed.
    case upload(BlobTransportError)
}

/// What a publish failed with, and the one message the composer shows for it (web `showCommitErrorToast`,
/// `usePost.tsx`): the storage quota first, then a lost session, then the image size limits, else the generic copy.
/// Follow and tag failures keep their own copy.
enum ComposeFailure: Error, Equatable, Sendable {
    /// A write through the FFI (file record, post, tag) or the session.
    case write(SocialWriteError)
    case media(MediaError)
    /// The publish was stopped before it finished: the sheet closed, or the background time ran out. What was sent
    /// stays.
    case cancelled

    /// Web `STORAGE_QUOTA_REACHED_MESSAGE` (`storageQuota.ts`), for a 507 on any PUT.
    static let storageLimitMessage = "You have reached your storage limit. Contact support to request more space."
    /// Web `showSessionExpiredToast` (`usePost.tsx`), for a 401 or no session.
    static let sessionExpiredMessage = "Session expired. Please sign in."
    /// Web `IMAGE_UPLOAD_SIZE_LIMIT_MESSAGES` (`imageUploadSizeLimit.ts`), with its `20MB` and `5MB` labels.
    static let rawSizeLimitMessage = "Image is too large. Maximum size is 20MB."
    static let gifSizeLimitMessage = "This GIF exceeds the 5MB upload limit and cannot be compressed. Please use a smaller GIF."
    static let rasterSizeLimitMessage = "Image could not be compressed below 5MB. Please use a smaller or lower-resolution image."
    /// Web `formatAttachmentRejection` for one unsupported file (`usePostInput.ts`), listing the types the composer
    /// uploads (`AttachmentTypes`; HEIC arrives as JPEG), where the web lists every specs type.
    static func unsupportedTypeMessage(acceptsFiles: Bool = FeatureFlags.postFileAttachments) -> String {
        "Unsupported file type. Supported: \(AttachmentTypes.supportedList(acceptsFiles: acceptsFiles))."
    }

    /// Static copy, never the SDK's or the server's own text.
    func message(isReply: Bool, isRepost: Bool = false) -> String {
        if httpStatus == 507 { return Self.storageLimitMessage }
        if isSessionExpired { return Self.sessionExpiredMessage }
        if case .media(.preparation(let error)) = self {
            switch error {
            case .tooLarge: return Self.rawSizeLimitMessage
            case .gifTooLarge: return Self.gifSizeLimitMessage
            case .cannotCompress: return Self.rasterSizeLimitMessage
            case .unsupportedType: return Self.unsupportedTypeMessage()
            case .unreadable: break
            }
        }
        // Web `usePost.tsx` fallbacks.
        if isRepost { return "Could not repost. Try again." }
        return isReply ? "Could not post reply. Try again." : "Could not create post. Try again."
    }

    /// The copy of a failed edit of a post (web `usePost.tsx`'s edit catch): a lost session (none, or a 401) is "Session
    /// expired. Please sign in.", anything else "Could not update post. Try again.". There is no storage-limit case.
    var editMessage: String {
        isSessionExpired ? Self.sessionExpiredMessage : "Could not update post. Try again."
    }

    /// The Edit profile form's copy (web `useProfileForm`'s catch): a size limit keeps its copy, a lost session (none,
    /// or a 401) is "Session expired. Please sign in.", a 403 "Could not save profile", and anything else "Could not
    /// update profile", a 507 included (the form has no storage copy), as a specs refusal or a cancelled save.
    var profileMessage: String { profileFormMessage(fallback: "Could not update profile") }

    /// The same for the form that creates the first profile (the onboarding's): the web's catch says "Could not
    /// refresh profile" there.
    var profileCreateMessage: String { profileFormMessage(fallback: "Could not refresh profile") }

    private func profileFormMessage(fallback: String) -> String {
        if case .media(.preparation(let error)) = self {
            switch error {
            case .tooLarge: return Self.rawSizeLimitMessage
            case .gifTooLarge: return Self.gifSizeLimitMessage
            case .cannotCompress: return Self.rasterSizeLimitMessage
            case .unsupportedType, .unreadable: break
            }
        }
        if isSessionExpired { return Self.sessionExpiredMessage }
        if httpStatus == 403 { return "Could not save profile" }
        return fallback
    }

    /// The HTTP status the homeserver answered, for the blob PUT or for an FFI write.
    var httpStatus: Int? {
        switch self {
        case .write(let error): return error.httpStatus
        case .media(.upload(.http(let status, _, _))): return status
        case .media, .cancelled: return nil
        }
    }

    /// No session, or the homeserver answered 401 (web `requiresLogin`).
    var isSessionExpired: Bool {
        self == .write(.notSignedIn) || httpStatus == 401
    }
}
