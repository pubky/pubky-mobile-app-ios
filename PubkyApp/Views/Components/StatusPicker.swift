import SwiftUI

/// Web `StatusPickerWrapper`'s trigger, at the end of the own profile's header: the status's emoji, its text in bold 16,
/// and a chevron that turns while the picker is open. `status` is what the profile shows (`ProfileStatusModel.shown`).
struct StatusPickerButton: View {
    let status: String
    let isOpen: Bool
    let action: () -> Void

    var body: some View {
        let parsed = ProfileStatus.parse(status)
        Button(action: action) {
            HStack(spacing: Spacing.s1) {
                if !parsed.emoji.isEmpty {
                    Text(parsed.emoji)
                        .font(PubkyFont.body)
                        .accessibilityHidden(true)
                }
                Text(parsed.text)
                    .font(.custom(PubkyFont.Family.bold, size: 16, relativeTo: .body))
                    .multilineTextAlignment(.leading)
                    .fixedSize(horizontal: false, vertical: true)
                Image(.iconChevronDown)
                    .resizable()
                    .frame(width: 24, height: 24)
                    .rotationEffect(.degrees(isOpen ? 180 : 0))
                    .animation(.easeInOut(duration: 0.3), value: isOpen)
                    .accessibilityHidden(true)
            }
            .foregroundStyle(Color.baseForeground)
            .frame(minHeight: 32)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(parsed.text)
        .accessibilityHint("Choose a status to display on your profile")
        .accessibilityIdentifier(AccessibilityID.profileStatus)
    }
}

/// Web `StatusPickerContent` in its mobile bottom sheet: the eight statuses, then a custom one. Choosing one calls
/// `select` with what `profile.json` stores (the predefined key, or the trimmed custom text); closing the sheet and
/// saving are the caller's. There is no emoji button: the keyboard's own emoji key puts the emoji in the field, where
/// `ProfileStatus.parse` finds it, as it does in a status written by the web.
struct StatusPickerSheet: View {
    private let current: String
    private let select: (String) -> Void
    @State private var draft: StatusPickerDraft

    init(current: String, select: @escaping (String) -> Void) {
        self.current = current
        self.select = select
        _draft = State(initialValue: StatusPickerDraft(current: current))
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: Spacing.s2) {
                Text("Select Status")
                    .font(.custom(PubkyFont.Family.bold, size: 24, relativeTo: .title2))
                    .foregroundStyle(Color.baseForeground)
                    .accessibilityAddTraits(.isHeader)
                    .padding(.bottom, Spacing.s2)
                ForEach(ProfileStatus.options) { option in
                    optionRow(option)
                }
                Text("Custom Status")
                    .textCase(.uppercase)
                    .font(PubkyFont.label)
                    .tracking(1.2)
                    .foregroundStyle(Color.baseMutedForeground)
                    .padding(.top, Spacing.s1)
                TextField("Add status", text: $draft.text)
                    .font(.custom(PubkyFont.Family.medium, size: 16, relativeTo: .body))
                    .foregroundStyle(Color.baseForeground)
                    .submitLabel(.done)
                    .onSubmit {
                        if let submission = draft.submission { select(submission) }
                    }
                    .onChange(of: draft.text) {
                        draft.textChanged()
                    }
                    .padding(.horizontal, Spacing.s5)
                    .padding(.vertical, Spacing.s4)
                    .overlay {
                        RoundedRectangle(cornerRadius: 6)
                            .strokeBorder(Color.baseInput, style: StrokeStyle(lineWidth: 1, dash: [4]))
                    }
                    .accessibilityIdentifier(AccessibilityID.statusCustomField)
            }
            .padding(.horizontal, Spacing.s4)
            .padding(.vertical, Spacing.s6)
        }
        .background(Color.baseBackground)
        .presentationDetents([.medium, .large])
        .presentationBackground(Color.baseBackground)
        .presentationDragIndicator(.visible)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.statusPickerScreen)
    }

    /// An option: its emoji (an empty circle for No Status), its label, and a check when it is the current status.
    private func optionRow(_ option: ProfileStatus.Option) -> some View {
        let isSelected = ProfileStatus.isSelected(option.value, current: current)
        return Button {
            select(option.value)
        } label: {
            HStack(spacing: Spacing.s2) {
                if option.emoji.isEmpty {
                    Circle()
                        .strokeBorder(Color.baseBorder, lineWidth: 1)
                        .frame(width: 16, height: 16)
                        .accessibilityHidden(true)
                } else {
                    Text(option.emoji)
                        .accessibilityHidden(true)
                }
                Text(option.label)
                    .font(.custom(PubkyFont.Family.medium, size: 16, relativeTo: .body))
                    .foregroundStyle(isSelected ? Color.baseForeground : Color.baseMutedForeground)
                Spacer(minLength: Spacing.s2)
                if isSelected {
                    Image(.iconCheck)
                        .resizable()
                        .frame(width: 20, height: 20)
                        .foregroundStyle(Color.baseForeground)
                        .accessibilityHidden(true)
                }
            }
            .frame(minHeight: 44)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(isSelected ? .isSelected : [])
        .accessibilityIdentifier(AccessibilityID.statusOption(option.value))
    }
}
