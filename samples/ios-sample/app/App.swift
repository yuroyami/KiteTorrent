import KiteSample
import SwiftUI
import UIKit

@main
struct SampleApp: App {
    @Environment(\.scenePhase) private var phase
    @StateObject private var model = Model()

    var body: some Scene {
        WindowGroup {
            Screen(model: model)
                .onOpenURL { model.add($0.absoluteString) } // Info.plist says that the app takes magnet links
        }
        .onChange(of: phase) { new in
            if new == .active { model.start() }
            if new == .background { model.stop() }
        }
    }
}

struct Screen: View {
    @ObservedObject var model: Model
    @State private var link = ""

    var body: some View {
        VStack(alignment: .leading) {
            TextField("magnet:?xt=…", text: $link)
            Button("Download") { model.add(link) }
            Text(model.error)
            ForEach(model.downloads, id: \.name) { Text("\($0.name): \($0.percent)% \(describe($0.state))") }
        }
        .padding()
    }

    private func describe(_ state: TorrentState) -> String {
        switch state {
        case .downloading: return "downloading"
        case .seeding: return "seeding"
        case .paused: return "paused"
        default: return state.name.lowercased()
        }
    }
}

@MainActor
final class Model: ObservableObject {
    @Published var downloads: [Download] = []
    @Published var error = ""
    private let engine = Downloads()
    private var watching: Task<Void, Never>?
    // The last start or stop. One comes after the other, however fast the user switches between apps.
    private var last: Task<Void, Never>?

    func start() {
        let before = last
        last = Task {
            await before?.value
            await attempt { try await self.engine.start() }
            // A link can come as an argument too. That is how the project tries this app.
            if let link = CommandLine.arguments.dropFirst().first(where: { $0.hasPrefix("magnet:") }) { add(link) }
        }
        watching?.cancel()
        watching = Task {
            while !Task.isCancelled {
                await attempt { self.downloads = try await self.engine.list() }
                try? await Task.sleep(nanoseconds: 1_000_000_000)
            }
        }
    }

    /// iOS stops the app soon after it has left the screen. This asks for the time to save.
    func stop() {
        watching?.cancel()
        let before = last
        let time = UIApplication.shared.beginBackgroundTask()
        last = Task {
            await before?.value
            await attempt { try await self.engine.stop() }
            UIApplication.shared.endBackgroundTask(time)
        }
    }

    func add(_ link: String) {
        Task { await attempt { try await self.engine.add(link: link) } }
    }

    private func attempt(_ what: () async throws -> Void) async {
        do {
            try await what()
        } catch is CancellationError {
            // nobody waits for it any more
        } catch {
            self.error = error.localizedDescription
        }
    }
}
