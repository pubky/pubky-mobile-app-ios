import Foundation

enum NexusError: Error, Equatable, Sendable {
    case network
    case notFound
    case badStatus(Int)
    case decoding(String)
    case encoding
}

/// Typed HTTP access to Nexus. Nexus is a public, unauthenticated API; the only per-user input is
/// the optional `viewer_id` query parameter carried by the endpoint builders.
struct NexusClient: Sendable {
    let http: any HTTPClient

    private static let decoder = JSONDecoder()
    private static let encoder = JSONEncoder()

    init(http: any HTTPClient) {
        self.http = http
    }

    func get<T: Decodable>(_ type: T.Type, from url: URL) async throws(NexusError) -> T {
        var request = URLRequest(url: url)
        request.httpMethod = "GET"
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.timeoutInterval = 20
        return try await send(request, decoding: type)
    }

    func post<Body: Encodable, T: Decodable>(_ type: T.Type, to url: URL, body: Body) async throws(NexusError) -> T {
        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.timeoutInterval = 20
        do {
            request.httpBody = try Self.encoder.encode(body)
        } catch {
            throw NexusError.encoding
        }
        return try await send(request, decoding: type)
    }

    private func send<T: Decodable>(_ request: URLRequest, decoding type: T.Type) async throws(NexusError) -> T {
        let data: Data
        let response: HTTPURLResponse
        do {
            (data, response) = try await http.data(for: request)
        } catch {
            throw NexusError.network
        }
        switch response.statusCode {
        case 200...299:
            break
        case 404:
            throw NexusError.notFound
        default:
            throw NexusError.badStatus(response.statusCode)
        }
        do {
            return try Self.decoder.decode(type, from: data)
        } catch {
            throw NexusError.decoding(String(describing: error))
        }
    }
}
