import SwiftUI

struct LicenseView: View {
    @Environment(\.dismiss) private var dismiss
    @State private var selection = LicenseNotices.core
    @State private var loaded: LicenseNotices?
    @State private var pages = [String]()
    @State private var query = ""
    @State private var page = 0
    @FocusState private var searchFocused: Bool

    var body: some View {
        let visible = query.isEmpty ? pages : pages.filter { $0.localizedStandardContains(query) }
        let index = max(0, min(page, visible.count - 1))
        NavigationStack {
            VStack(spacing: 0) {
                VStack(alignment: .leading, spacing: 12) {
                    #if os(macOS)
                    MacPageHeading(title: "许可声明", symbol: "doc.text")
                    #endif
                    Picker("组件", selection: $selection) {
                        ForEach(LicenseNotices.allCases, id: \.self) { item in
                            Text(verbatim: item.title).tag(item)
                        }
                    }
                    .pickerStyle(.menu)
                    .accessibilityIdentifier("license-component")
                    TextField("筛选包含关键词的页面", text: $query,
                              prompt: Text("筛选包含关键词的页面").foregroundColor(ChirpTheme.muted))
                        .focused($searchFocused)
                        .chirpInput(isFocused: searchFocused) { searchFocused = true }
                        .accessibilityIdentifier("license-search")
                }
                .padding().frame(maxWidth: .infinity, alignment: .leading)
                Divider()
                Group {
                    if loaded != selection {
                        ProgressView()
                    } else if pages.isEmpty {
                        Label("未能读取本机的许可声明。", systemImage: "doc.badge.ellipsis")
                            .foregroundStyle(ChirpTheme.secondary)
                    } else if visible.isEmpty {
                        Label("未找到匹配的页面", systemImage: "magnifyingglass")
                            .foregroundStyle(ChirpTheme.secondary)
                    } else {
                        ScrollView {
                            Text(verbatim: visible[index])
                                .font(.callout)
                                .textSelection(.enabled)
                                .frame(maxWidth: .infinity, alignment: .leading)
                                .padding()
                                .accessibilityIdentifier("license-text")
                        }
                        .id(visible[index])
                        #if os(iOS)
                        .scrollDismissesKeyboard(.immediately)
                        #endif
                    }
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                #if os(macOS)
                HStack {
                    MacSheetMute()
                    navigation(index, count: visible.count)
                    Spacer()
                    Button("完成") { dismiss() }.keyboardShortcut(.defaultAction)
                }
                .macSheetFooter()
                #else
                navigation(index, count: visible.count).phoneFooter()
                #endif
            }
            .foregroundStyle(ChirpTheme.ink)
            #if os(iOS)
            .navigationTitle("许可声明")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { PhoneSheetMute() }
                ToolbarItem(placement: .confirmationAction) {
                    Button("完成") { dismiss() }.accessibilityIdentifier("close-licenses")
                }
            }
            #endif
        }
        #if os(macOS)
        .frame(minWidth: 480, idealWidth: 640, minHeight: 400, idealHeight: 600)
        #endif
        .onChange(of: query) { page = 0 }
        .task(id: selection) {
            let item = selection
            pages = []
            page = 0
            query = ""
            let text = await Task.detached(priority: .userInitiated) {
                guard let url = item.url, let raw = try? String(contentsOf: url, encoding: .utf8) else { return [String]() }
                return LicenseNotices.pages(raw)
            }.value
            guard !Task.isCancelled, selection == item else { return }
            pages = text
            loaded = item
        }
    }

    @ViewBuilder private func navigation(_ index: Int, count: Int) -> some View {
        if count > 0 {
            GlassEffectContainer(spacing: 12) {
                HStack(spacing: 14) {
                    Button("上一页", systemImage: "chevron.backward") { page = index - 1 }
                        .buttonStyle(ChirpGlassCircleStyle(side: 36))
                        .disabled(index == 0).accessibilityIdentifier("license-previous")
                    MessageText("第 \(index + 1) 页，共 \(count) 页")
                        .font(.subheadline.weight(.medium))
                        .monospacedDigit().multilineTextAlignment(.center)
                        .foregroundStyle(ChirpTheme.secondary)
                    Button("下一页", systemImage: "chevron.forward") { page = index + 1 }
                        .buttonStyle(ChirpGlassCircleStyle(side: 36))
                        .disabled(index + 1 == count).accessibilityIdentifier("license-next")
                }
            }
            #if os(iOS)
            .frame(maxWidth: .infinity)
            #endif
        }
    }
}
