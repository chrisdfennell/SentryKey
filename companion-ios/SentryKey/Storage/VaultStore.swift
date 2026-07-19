import Foundation
import Combine

/// Keychain-backed vault. Stores the whole account list as one encrypted
/// Keychain item (secrets never touch UserDefaults). Publishes changes for SwiftUI.
final class VaultStore: ObservableObject {
    @Published private(set) var accounts: [TwoFactorAccount] = []
    /// Set when the most recent save could not be written to the Keychain. The UI
    /// can observe this to alert the user instead of falsely reporting success.
    @Published var lastError: String?

    private let service = "com.sentrykey.vault"
    private let key = "accounts"

    init() {
        accounts = load()
    }

    // MARK: - Mutations

    func add(_ account: TwoFactorAccount) {
        let previous = accounts
        accounts.append(account)
        if !persist() { accounts = previous; lastError = "Couldn't save to the Keychain. Your change was not stored." }
    }

    func delete(_ account: TwoFactorAccount) {
        let previous = accounts
        accounts.removeAll { $0 == account }
        if !persist() { accounts = previous; lastError = "Couldn't save to the Keychain. Your change was not stored." }
    }

    /// Serializes to the watch vault string: "label:secret,label:secret".
    /// The watch splits each entry on its LAST colon, so labels may contain colons.
    func toVaultString() -> String {
        accounts.map { "\($0.label):\($0.secret)" }.joined(separator: ",")
    }

    /// Parses the watch vault string "label:secret,label:secret" back into
    /// accounts (split each entry on its LAST colon, mirroring the watch). Used
    /// by watch -> phone recovery.
    static func parseVaultString(_ s: String) -> [TwoFactorAccount] {
        var out: [TwoFactorAccount] = []
        for rawPair in s.split(separator: ",") {
            let pair = rawPair.trimmingCharacters(in: .whitespaces)
            guard let colon = pair.lastIndex(of: ":") else { continue }
            let label = String(pair[..<colon]).trimmingCharacters(in: .whitespaces)
            let secret = String(pair[pair.index(after: colon)...]).trimmingCharacters(in: .whitespaces)
            if !label.isEmpty && !secret.isEmpty {
                out.append(TwoFactorAccount(label: label, secret: secret))
            }
        }
        return out
    }

    // MARK: - Persistence

    /// Writes the vault to the Keychain. Returns false (without destroying the
    /// existing item) if anything fails. Uses update-then-add rather than
    /// delete-then-add so there is never a moment where the vault is absent — a
    /// crash mid-write can no longer wipe every stored secret.
    @discardableResult
    private func persist() -> Bool {
        guard let data = try? JSONEncoder().encode(accounts) else { return false }
        let base: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: key
        ]
        // Try to update the existing item in place first.
        let updateStatus = SecItemUpdate(base as CFDictionary, [kSecValueData as String: data] as CFDictionary)
        if updateStatus == errSecSuccess { return true }
        // No item yet — create it (this branch also sets the accessibility class).
        if updateStatus == errSecItemNotFound {
            var addQuery = base
            addQuery[kSecValueData as String] = data
            addQuery[kSecAttrAccessible as String] = kSecAttrAccessibleWhenUnlockedThisDeviceOnly
            return SecItemAdd(addQuery as CFDictionary, nil) == errSecSuccess
        }
        return false
    }

    private func load() -> [TwoFactorAccount] {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: key,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne
        ]
        var result: AnyObject?
        guard SecItemCopyMatching(query as CFDictionary, &result) == errSecSuccess,
              let data = result as? Data,
              let decoded = try? JSONDecoder().decode([TwoFactorAccount].self, from: data) else {
            return []
        }
        return decoded
    }
}
