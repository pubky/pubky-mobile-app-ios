import SwiftUI
import UIKit

/// Which of a post's images and videos the viewer opens on.
struct MediaViewerStart: Identifiable {
    let id: Int
}

/// What tapping a post's picture opens (the carousel dialog of the web's `PostAttachmentsImagesAndVideos`): every image
/// and video of the post, swiped through, each picture whole and full size (`main`), with a "2/3" counter and a close
/// button. A picture zooms with a pinch or a double tap, the phone's version of the web's Fullscreen button, and a
/// swipe down closes the viewer.
struct MediaViewer: View {
    let files: [NexusFileDetails]
    let endpoints: NexusEndpoints
    @State private var index: Int
    /// How far a swipe down has pulled the picture, which fades the backdrop.
    @State private var pull: CGFloat = 0

    @Environment(\.dismiss) private var dismiss

    init(files: [NexusFileDetails], start: Int, endpoints: NexusEndpoints) {
        self.files = files
        self.endpoints = endpoints
        _index = State(initialValue: min(max(start, 0), max(files.count - 1, 0)))
    }

    var body: some View {
        TabView(selection: $index) {
            ForEach(Array(files.enumerated()), id: \.element.uri) { offset, file in
                MediaViewerPage(file: file, endpoints: endpoints, isCurrent: offset == index, pull: $pull) { dismiss() }
                    .tag(offset)
            }
        }
        .tabViewStyle(.page(indexDisplayMode: .never))
        .background(Color.black.opacity(1 - min(pull / 400, 0.6)).ignoresSafeArea())
        .overlay(alignment: .topTrailing) {
            Button {
                dismiss()
            } label: {
                Image(.iconX)
                    .resizable()
                    .frame(width: 16, height: 16)
                    .foregroundStyle(Color.baseSecondaryForeground)
                    .frame(width: 32, height: 32)
                    // The web's `rgba(5,5,10,0.30)` sits on its dimmed backdrop; over a full-screen white picture it needs more.
                    .background(Color(red: 5 / 255, green: 5 / 255, blue: 10 / 255).opacity(0.6), in: Circle())
                    .frame(width: 44, height: 44)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .padding(Spacing.s2)
            .opacity(pull > 0 ? 0 : 1)
            .accessibilityLabel("Close")
            .accessibilityIdentifier(AccessibilityID.mediaViewerClose)
        }
        .overlay(alignment: .bottom) {
            if files.count > 1 {
                Text("\(index + 1)/\(files.count)")
                    .font(PubkyFont.caption)
                    .foregroundStyle(Color.baseMutedForeground)
                    .padding(.bottom, Spacing.s4)
                    .opacity(pull > 0 ? 0 : 1)
                    .accessibilityLabel("\(index + 1) of \(files.count)")
            }
        }
        .statusBarHidden()
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.mediaViewer)
    }
}

private struct MediaViewerPage: View {
    let file: NexusFileDetails
    let endpoints: NexusEndpoints
    let isCurrent: Bool
    @Binding var pull: CGFloat
    let close: () -> Void

    @Environment(LocalPostsModel.self) private var localPosts: LocalPostsModel?
    @Environment(\.imageLoader) private var loader
    @Environment(\.displayScale) private var displayScale
    @State private var image: UIImage?
    @State private var failed = false

    private var localURL: URL? { localPosts?.localFileURL(for: file.uri) }

    var body: some View {
        if file.isVideo {
            VideoAttachment(url: MediaAttachmentsView.playbackURL(file, local: localURL, endpoints: endpoints), name: file.name)
                .aspectRatio(16 / 10, contentMode: .fit)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
        } else {
            ZoomableImage(image: image, onPull: { if isCurrent { pull = $0 } }, onClose: close)
                .ignoresSafeArea()
                .overlay {
                    if image == nil {
                        if failed {
                            Image(.iconPicture).resizable().frame(width: 24, height: 24).foregroundStyle(Color.baseMutedForeground)
                        } else {
                            ProgressView().tint(Color.baseMutedForeground)
                        }
                    }
                }
                .accessibilityElement()
                .accessibilityLabel(file.name)
                .accessibilityAddTraits(.isImage)
                .task(id: file.uri) { await load() }
        }
    }

    /// The card's picture first, already in memory, then the full one (web: `feed` until `main` has loaded).
    private func load() async {
        let previewURL = localURL ?? endpoints.fileURL(relativePath: file.urls.feedOrMain)
        if image == nil {
            image = [MediaAttachmentsView.singlePoints, MediaAttachmentsView.tilePoints].lazy
                .compactMap { loader.cachedImage(for: ImageRequest(url: previewURL, points: $0, scale: displayScale)) }
                .first
        }
        let full = ImageRequest(url: localURL ?? endpoints.fileURL(relativePath: file.urls.main), maxPixelSize: ImageRequest.steps[ImageRequest.steps.count - 1])
        if let loaded = await loader.image(for: full) {
            image = loaded
        } else if image == nil, !Task.isCancelled {
            failed = true
        }
    }
}

/// A picture in a `UIScrollView`, which zooms it (pinch, or a double tap at a point and back) and pans it while zoomed.
/// At full size it can be pulled down; let go far enough, or fast enough, it closes.
private struct ZoomableImage: UIViewRepresentable {
    let image: UIImage?
    let onPull: (CGFloat) -> Void
    let onClose: () -> Void

    func makeCoordinator() -> Coordinator { Coordinator() }

    func makeUIView(context: Context) -> ZoomingScrollView {
        let scrollView = ZoomingScrollView()
        scrollView.delegate = context.coordinator
        scrollView.minimumZoomScale = 1
        scrollView.maximumZoomScale = 4
        scrollView.alwaysBounceVertical = true
        scrollView.showsVerticalScrollIndicator = false
        scrollView.showsHorizontalScrollIndicator = false
        scrollView.contentInsetAdjustmentBehavior = .never
        scrollView.backgroundColor = .clear
        let imageView = UIImageView()
        imageView.contentMode = .scaleAspectFit
        scrollView.addSubview(imageView)
        context.coordinator.scrollView = scrollView
        context.coordinator.imageView = imageView
        scrollView.onResize = { [weak coordinator = context.coordinator] in coordinator?.layout() }
        let doubleTap = UITapGestureRecognizer(target: context.coordinator, action: #selector(Coordinator.doubleTapped(_:)))
        doubleTap.numberOfTapsRequired = 2
        scrollView.addGestureRecognizer(doubleTap)
        return scrollView
    }

    func updateUIView(_ scrollView: ZoomingScrollView, context: Context) {
        context.coordinator.onPull = onPull
        context.coordinator.onClose = onClose
        context.coordinator.show(image)
    }

    /// Reports a new size (a first layout, a rotation), not the layouts zooming and scrolling make.
    final class ZoomingScrollView: UIScrollView {
        var onResize: (() -> Void)?
        private var lastSize: CGSize = .zero

        override func layoutSubviews() {
            super.layoutSubviews()
            guard bounds.size != lastSize else { return }
            lastSize = bounds.size
            onResize?()
        }
    }

    @MainActor
    final class Coordinator: NSObject, UIScrollViewDelegate {
        weak var scrollView: UIScrollView?
        weak var imageView: UIImageView?
        var onPull: (CGFloat) -> Void = { _ in }
        var onClose: () -> Void = {}

        /// How far down, in points, a picture at full size is pulled before letting go closes it.
        private static let closeDistance: CGFloat = 120

        func show(_ image: UIImage?) {
            guard let imageView, imageView.image !== image else { return }
            let previous = imageView.image?.size
            imageView.image = image
            // The full picture replacing the card's has its shape and keeps the zoom; anything else is laid out again.
            guard let size = image?.size, let previous, previous.width > 0, size.width > 0,
                  abs(previous.height / previous.width - size.height / size.width) < 0.01
            else { return layout() }
        }

        /// Fits the picture to the bounds at zoom 1, centred.
        func layout() {
            guard let scrollView, let imageView, let image = imageView.image, image.size.width > 0, image.size.height > 0 else { return }
            let bounds = scrollView.bounds.size
            guard bounds.width > 0, bounds.height > 0 else { return }
            scrollView.zoomScale = 1
            let fit = min(bounds.width / image.size.width, bounds.height / image.size.height)
            imageView.frame = CGRect(origin: .zero, size: CGSize(width: image.size.width * fit, height: image.size.height * fit))
            scrollView.contentSize = imageView.frame.size
            center()
        }

        private func center() {
            guard let scrollView, let imageView else { return }
            let bounds = scrollView.bounds.size
            let horizontal = max(0, (bounds.width - imageView.frame.width) / 2)
            let vertical = max(0, (bounds.height - imageView.frame.height) / 2)
            scrollView.contentInset = UIEdgeInsets(top: vertical, left: horizontal, bottom: vertical, right: horizontal)
        }

        func viewForZooming(in scrollView: UIScrollView) -> UIView? { imageView }

        func scrollViewDidZoom(_ scrollView: UIScrollView) { center() }

        func scrollViewDidScroll(_ scrollView: UIScrollView) {
            guard scrollView.zoomScale <= scrollView.minimumZoomScale else { return onPull(0) }
            onPull(max(0, -(scrollView.contentOffset.y + scrollView.contentInset.top)))
        }

        func scrollViewWillEndDragging(_ scrollView: UIScrollView, withVelocity velocity: CGPoint, targetContentOffset: UnsafeMutablePointer<CGPoint>) {
            guard scrollView.zoomScale <= scrollView.minimumZoomScale else { return }
            let pulled = -(scrollView.contentOffset.y + scrollView.contentInset.top)
            // `velocity` is the content's, in points per millisecond: pulling down is negative.
            if pulled > Self.closeDistance || (pulled > 20 && velocity.y < -1.5) {
                onClose()
            }
        }

        @objc func doubleTapped(_ recognizer: UITapGestureRecognizer) {
            guard let scrollView, let imageView else { return }
            if scrollView.zoomScale > scrollView.minimumZoomScale {
                scrollView.setZoomScale(scrollView.minimumZoomScale, animated: true)
            } else {
                let point = recognizer.location(in: imageView)
                let scale: CGFloat = 2.5
                let size = CGSize(width: scrollView.bounds.width / scale, height: scrollView.bounds.height / scale)
                scrollView.zoom(to: CGRect(x: point.x - size.width / 2, y: point.y - size.height / 2, width: size.width, height: size.height), animated: true)
            }
        }
    }
}
