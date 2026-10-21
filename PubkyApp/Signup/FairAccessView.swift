import SwiftUI

extension AccessibilityID {
    static let fairAccessScreen = "screen.fairAccess"
    static let fairAccessPhoneScreen = "screen.fairAccessPhone"
    static let fairAccessCodeScreen = "screen.fairAccessCode"
    static let fairAccessReceiveCode = "fairAccess.receiveCode"
    static let fairAccessUnavailable = "fairAccess.unavailable"
    static let fairAccessBack = "fairAccess.back"
    static let fairAccessPhone = "fairAccess.phone"
    static let fairAccessPhoneValid = "fairAccess.phoneValid"
    static let fairAccessSendCode = "fairAccess.sendCode"
    static let fairAccessCode = "fairAccess.code"
    static let fairAccessResend = "fairAccess.resend"
    static let fairAccessVerify = "fairAccess.verify"
    static let fairAccessMessage = "fairAccess.message"
}

/// "New here?" with `FeatureFlags.phoneSignup` (web `/onboarding/human`, its SMS path, then `/onboarding/install`): by step,
/// Selection, Phone, Code, then Install (`JoinView`), whose Continue hands `signUp` the invite code.
struct FairAccessScreen: View {
    let model: FairAccessModel
    /// The sign-up attempt's notice, shown on Install.
    var notice: SignInNotice? = nil
    var isStarting = false
    /// Back from Selection: the sign-in screen. `RootView` also clears the session's notice there.
    let close: () -> Void
    /// Install's Back: `model.startOver()` and the session's notice cleared, both from `RootView`, so an earlier
    /// attempt's notice shows neither on the sign-in screen nor on the next Install.
    let startOver: () -> Void
    let signUp: (SignupInvite) -> Void

    var body: some View {
        switch model.step {
        case .selection:
            SelectionStep(model: model, close: close)
        case .phoneInput:
            PhoneStep(model: model)
        case .phoneCode:
            CodeStep(model: model)
        case .install:
            JoinView(
                notice: notice,
                isStarting: isStarting,
                back: { startOver() },
                continueWithRing: {
                    if let invite = model.invite { signUp(invite) }
                }
            )
        }
    }
}

// MARK: - Pieces the steps share

/// The JoinView layout (web `Page`): a scroll view with the Pubky logo, then what the step shows.
private struct StepScaffold<Content: View>: View {
    let id: String
    let content: Content

    init(id: String, @ViewBuilder content: () -> Content) {
        self.id = id
        self.content = content()
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: Spacing.s6) {
                Image(.pubkyLogo)
                    .resizable()
                    .scaledToFit()
                    .frame(width: 109, height: 36)
                    .accessibilityLabel("Pubky")
                content
            }
            .padding(.horizontal, Spacing.s4)
            .padding(.vertical, Spacing.s6)
        }
        .scrollDismissesKeyboard(.interactively)
        .background(Color.baseBackground.ignoresSafeArea())
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(id)
    }
}

/// The card of a step (web `IllustratedCard` without its picture, which the mobile layout hides).
private struct StepCard<Content: View>: View {
    let content: Content

    init(@ViewBuilder content: () -> Content) {
        self.content = content()
    }

    var body: some View {
        VStack(alignment: .leading, spacing: Spacing.s6) {
            content
        }
        .padding(Spacing.s6)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Color.baseCard, in: RoundedRectangle(cornerRadius: 8))
    }
}

/// A card's title and its muted lines (web `h3` over `text-secondary-foreground/80` text).
private struct CardHeader: View {
    let title: String
    let lines: [String]

    var body: some View {
        VStack(alignment: .leading, spacing: Spacing.s3) {
            Text(title)
                .font(.custom(PubkyFont.Family.bold, size: 24, relativeTo: .title2))
                .foregroundStyle(Color.baseForeground)
                .fixedSize(horizontal: false, vertical: true)
                .accessibilityAddTraits(.isHeader)
            VStack(alignment: .leading, spacing: 0) {
                ForEach(lines, id: \.self) { line in
                    Text(line)
                        .font(.custom(PubkyFont.Family.medium, size: 16, relativeTo: .body))
                        .foregroundStyle(Color.baseSecondaryForeground.opacity(0.8))
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
        }
    }
}

/// The web's toast on these steps, as a line under the field (`FeedbackView`'s error line). The step announces it, from a
/// view that is always there: a line that appears starts with its text, so a change handler of its own never fires.
private struct MessageLine: View {
    let text: String?

    var body: some View {
        if let text {
            Text(text)
                .font(PubkyFont.caption)
                .foregroundStyle(Color.baseDestructive)
                .fixedSize(horizontal: false, vertical: true)
                .frame(maxWidth: .infinity, alignment: .leading)
                .accessibilityIdentifier(AccessibilityID.fairAccessMessage)
        }
    }
}

// MARK: - Selection

/// Web `HumanSelection`: "Prove you're not a Robot.", the SMS card in its mobile layout and the legal footer. The web's
/// Lightning card and its typed invite code are not offered.
private struct SelectionStep: View {
    let model: FairAccessModel
    let close: () -> Void

    var body: some View {
        StepScaffold(id: AccessibilityID.fairAccessScreen) {
            StepHeader(lead: "Prove you're ", highlight: "not a Robot.", subtitle: "Verify quickly using your phone number.")
            smsCard
            footer
            Button("Back", action: close)
                .buttonStyle(.pubky(.outline, size: .large, fullWidth: false))
                .accessibilityIdentifier(AccessibilityID.fairAccessBack)
        }
        // Each time Selection appears: the model decides whether to ask (the web's hook fetches on every mount).
        .task { await model.loadAvailability() }
    }

    /// Web `HumanSmsCard`: a skeleton while the check runs; blurred, with an alert, when the phone path is not offered here.
    @ViewBuilder
    private var smsCard: some View {
        switch model.availability {
        case nil:
            ProgressView()
                .frame(maxWidth: .infinity, minHeight: 200)
                .background(Color.baseCard, in: RoundedRectangle(cornerRadius: 8))
                .accessibilityLabel("Checking availability")
        case .available?:
            cardContent
        case .geoblocked?:
            unavailable("Currently not available in your country")
        case .unavailable?:
            unavailable("Service temporarily unavailable")
        }
    }

    private func unavailable(_ text: String) -> some View {
        cardContent
            .opacity(0.6)
            .blur(radius: 5)
            .allowsHitTesting(false)
            .overlay {
                HStack(spacing: Spacing.s3) {
                    Image(.iconTriangleAlert)
                        .resizable()
                        .frame(width: 16, height: 16)
                        .accessibilityHidden(true)
                    Text(text)
                        .font(PubkyFont.buttonLabel)
                        .multilineTextAlignment(.leading)
                        .fixedSize(horizontal: false, vertical: true)
                }
                .foregroundStyle(Color.baseForeground)
                .padding(.horizontal, Spacing.s6)
                .padding(.vertical, Spacing.s3)
                .background(Color.baseDestructive.opacity(0.6), in: RoundedRectangle(cornerRadius: 8))
                .shadow(color: Color.baseBackground.opacity(0.5), radius: 12, x: 0, y: 8)
                .padding(Spacing.s4)
                .accessibilityElement(children: .combine)
                .accessibilityIdentifier(AccessibilityID.fairAccessUnavailable)
            }
    }

    private var cardContent: some View {
        StepCard {
            VStack(alignment: .leading, spacing: Spacing.s3) {
                HStack(spacing: Spacing.s4) {
                    Text("Phone Number")
                        .font(.custom(PubkyFont.Family.bold, size: 20, relativeTo: .title3))
                        .foregroundStyle(Color.baseForeground)
                        .fixedSize(horizontal: false, vertical: true)
                        .accessibilityAddTraits(.isHeader)
                    Spacer(minLength: 0)
                    // The web's Badge: `bg-primary text-primary-foreground`, not the brand colours.
                    Text("Free")
                        .textCase(.uppercase)
                        .font(PubkyFont.buttonLabel)
                        .tracking(0.35)
                        .foregroundStyle(Color.basePrimaryForeground)
                        .padding(.horizontal, Spacing.s2)
                        .padding(.vertical, 2)
                        .background(Color.basePrimary, in: RoundedRectangle(cornerRadius: 8))
                }
                Text("LESS PRIVATE, BUT EASY")
                    .font(PubkyFont.buttonLabel)
                    .tracking(1.4)
                    .foregroundStyle(Color.baseMutedForeground)
                    .fixedSize(horizontal: false, vertical: true)
            }
            VStack(alignment: .leading, spacing: Spacing.s2) {
                checkRow("1GB storage")
                checkRow("1MB/s speed limit")
            }
            Button {
                model.receiveCode()
            } label: {
                Label {
                    Text("Receive Code")
                } icon: {
                    Image(.iconSmartphone).resizable()
                }
            }
            .buttonStyle(.pubky(.secondary, size: .large))
            .disabled(model.availability != .available)
            .accessibilityIdentifier(AccessibilityID.fairAccessReceiveCode)
        }
    }

    private func checkRow(_ text: String) -> some View {
        HStack(spacing: Spacing.s2) {
            Image(.iconCheck)
                .resizable()
                .frame(width: 24, height: 24)
                .foregroundStyle(Color.baseForeground)
                .accessibilityHidden(true)
            Text(text)
                .font(.custom(PubkyFont.Family.medium, size: 16, relativeTo: .body))
                .foregroundStyle(Color.baseSecondaryForeground.opacity(0.8))
                .fixedSize(horizontal: false, vertical: true)
        }
    }

    /// Web `HumanFooter`. Terms of Service and Privacy Policy open pubky.app's pages in the in-app browser; "over 18
    /// years old." is text here: the web's is a dialog.
    private var footer: some View {
        VStack(alignment: .leading, spacing: Spacing.s3) {
            Text("By creating a Pubky account, you agree to the [Terms of Service](pubky-legal://terms), [Privacy Policy](pubky-legal://privacy), and confirm you are over 18 years old.")
            Text("Pubky is powered by [Pubky Core](https://pubky.org) and was built by Synonym Software, S.A. de C.V. ©2026. All rights reserved.")
        }
        .font(PubkyFont.caption)
        .foregroundStyle(Color.baseMutedForeground)
        .fixedSize(horizontal: false, vertical: true)
        .legalLinks()
    }
}

// MARK: - Phone

/// Web `HumanPhoneInput`: one field for the number with its country code, checked on Send Code.
private struct PhoneStep: View {
    let model: FairAccessModel
    @FocusState private var isFocused: Bool

    /// The inline error after a send was tried with an invalid number, else the web's toast for the last send.
    private var visibleMessage: String? {
        model.showsInvalidPhone ? FairAccessModel.invalidPhoneMessage : model.message
    }

    var body: some View {
        StepScaffold(id: AccessibilityID.fairAccessPhoneScreen) {
            StepHeader(lead: "Enter ", highlight: "Phone.", subtitle: "We will send you a verification code.")
            StepCard {
                CardHeader(title: "Phone number", lines: ["Enter your phone number, including country code (e.g. +1 for US)."])
                VStack(alignment: .leading, spacing: Spacing.s2) {
                    field
                    MessageLine(text: visibleMessage)
                }
                .onChange(of: visibleMessage) { _, message in
                    if let message { AccessibilityNotification.Announcement(message).post() }
                }
            }
            navigation
        }
        .onAppear { isFocused = true }
    }

    private var field: some View {
        HStack(spacing: Spacing.s3) {
            TextField(
                "Phone number",
                text: Binding(get: { model.phoneInput }, set: { model.updatePhoneInput($0) }),
                prompt: Text("+316XXXXXXXX").foregroundStyle(Color.baseBrand.opacity(0.5))
            )
            .font(.custom(PubkyFont.Family.medium, size: 16, relativeTo: .body))
            .foregroundStyle(Color.baseBrand)
            .keyboardType(.phonePad)
            .autocorrectionDisabled()
            .textInputAutocapitalization(.never)
            .focused($isFocused)
            .accessibilityLabel("Phone number")
            .accessibilityIdentifier(AccessibilityID.fairAccessPhone)
            if model.isPhoneValid {
                Image(.iconCircleCheck)
                    .resizable()
                    .frame(width: 24, height: 24)
                    .foregroundStyle(Color.baseBrand)
                    .accessibilityLabel("Valid number")
                    .accessibilityIdentifier(AccessibilityID.fairAccessPhoneValid)
            }
        }
        .padding(.horizontal, Spacing.s5)
        .padding(.vertical, Spacing.s2)
        .frame(minHeight: 48)
        .background(Color.baseBackground.opacity(0.2), in: RoundedRectangle(cornerRadius: 8))
        .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(Color.baseInput, style: StrokeStyle(lineWidth: 1, dash: [4])))
    }

    private var navigation: some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: Spacing.s4) {
                backButton(fullWidth: false)
                sendButton
            }
            VStack(spacing: Spacing.s3) {
                sendButton
                backButton(fullWidth: true)
            }
        }
    }

    private func backButton(fullWidth: Bool) -> some View {
        Button("Back") { model.backToSelection() }
            .buttonStyle(.pubky(.outline, size: .large, fullWidth: fullWidth))
            .disabled(!model.canGoBack)
            .accessibilityIdentifier(AccessibilityID.fairAccessBack)
    }

    private var sendButton: some View {
        Button {
            Task { await model.sendCode() }
        } label: {
            HStack(spacing: Spacing.s2) {
                if model.isSending { ProgressView().tint(Color.basePrimaryForeground) }
                Text("Send Code")
            }
        }
        .buttonStyle(.pubky(.action, size: .large))
        .disabled(model.isSending)
        .accessibilityIdentifier(AccessibilityID.fairAccessSendCode)
    }
}

// MARK: - Code

/// Web `HumanPhoneCode`: six boxes for the code, Resend (locked for 60 s) and Verify Code. There is no Back, as on the web.
private struct CodeStep: View {
    let model: FairAccessModel
    /// The field's own copy of the code, which takes the model's answer back: a `TextField` whose binding quietly keeps the
    /// old value would go on holding a digit the model refused (as `ArticleTitleField` does for the title).
    @State private var typed: String
    @FocusState private var isFocused: Bool
    /// The web's mobile boxes (`w-[33px]`, `px-2 py-4`): they grow with the text size and wrap as the web's do.
    @ScaledMetric(relativeTo: .title2) private var boxWidth: CGFloat = 33
    @ScaledMetric(relativeTo: .title2) private var boxHeight: CGFloat = 56

    init(model: FairAccessModel) {
        self.model = model
        _typed = State(initialValue: model.code)
    }

    var body: some View {
        StepScaffold(id: AccessibilityID.fairAccessCodeScreen) {
            StepHeader(lead: "Enter ", highlight: "Code.", subtitle: "We sent a 6-digit verification code to \(model.phoneNumber).")
            StepCard {
                CardHeader(
                    title: "Verification code",
                    lines: ["Enter the code you received on \(model.phoneNumber).", "It was likely sent by SMS, WhatsApp, or Telegram."]
                )
                VStack(alignment: .leading, spacing: Spacing.s2) {
                    boxes
                    MessageLine(text: model.message)
                }
                .onChange(of: model.message) { _, message in
                    if let message { AccessibilityNotification.Announcement(message).post() }
                }
            }
            navigation
        }
        .onAppear { isFocused = true }
    }

    /// Six boxes, each showing its digit, with one field over them that takes the typing: a tap anywhere on the boxes
    /// focuses it, a code from Messages fills it, and VoiceOver reads the field, not the boxes.
    private var boxes: some View {
        FlowLayout(spacing: Spacing.s3) {
            ForEach(0..<6, id: \.self) { index in
                box(at: index)
            }
        }
        .accessibilityHidden(true)
        .overlay {
            TextField("Verification code", text: $typed, prompt: Text(""))
                .keyboardType(.numberPad)
                .textContentType(.oneTimeCode)
                .autocorrectionDisabled()
                .foregroundStyle(.clear)
                .tint(.clear)
                .focused($isFocused)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .contentShape(Rectangle())
                .accessibilityLabel("Verification code")
                .accessibilityIdentifier(AccessibilityID.fairAccessCode)
                .onChange(of: typed) { _, text in
                    guard text != model.code else { return }
                    model.updateCode(text)
                    if model.code != text { typed = model.code }
                }
                .onChange(of: model.code) { _, current in
                    if current != typed { typed = current }
                }
        }
        // The field itself takes a tap only along its line of text.
        .onTapGesture { isFocused = true }
    }

    private func box(at index: Int) -> some View {
        let digits = Array(model.code)
        let isNext = isFocused && index == digits.count
        return Text(index < digits.count ? String(digits[index]) : "")
            .font(.custom(PubkyFont.Family.medium, size: 16, relativeTo: .body))
            .foregroundStyle(Color.baseBrand)
            .frame(width: boxWidth, height: boxHeight)
            .background(Color.baseBackground.opacity(0.2), in: RoundedRectangle(cornerRadius: 8))
            .overlay(
                RoundedRectangle(cornerRadius: 8)
                    .strokeBorder(isNext ? Color.baseBrand : Color.baseInput, style: StrokeStyle(lineWidth: 1, dash: [4]))
            )
    }

    private var navigation: some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: Spacing.s4) {
                resendButton
                verifyButton
            }
            VStack(spacing: Spacing.s3) {
                verifyButton
                resendButton
            }
        }
    }

    /// "Resend Code (60s)" counting down, then "Resend Code", which goes back to the number (it sends nothing).
    private var resendButton: some View {
        TimelineView(.periodic(from: .now, by: 1)) { _ in
            let secondsLeft = model.resendSecondsLeft
            Button(secondsLeft > 0 ? "Resend Code (\(secondsLeft)s)" : "Resend Code") {
                model.resend()
            }
            .buttonStyle(.pubky(.secondary, size: .large))
            .disabled(!model.canResend)
            .accessibilityIdentifier(AccessibilityID.fairAccessResend)
        }
    }

    private var verifyButton: some View {
        Button {
            Task { await model.verifyCode() }
        } label: {
            HStack(spacing: Spacing.s2) {
                if model.isVerifying { ProgressView().tint(Color.basePrimaryForeground) }
                Text("Verify Code")
            }
        }
        .buttonStyle(.pubky(.action, size: .large))
        .disabled(!model.isCodeComplete || model.isVerifying)
        .accessibilityIdentifier(AccessibilityID.fairAccessVerify)
    }
}
