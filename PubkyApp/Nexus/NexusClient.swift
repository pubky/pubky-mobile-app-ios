import Foundation

enum NexusError: Error, Equatable, Sendable {
    case network
    /// The task awaiting the request was cancelled (a row scrolled away, a newer search replaced it). Not a
    /// failure and never worth showing: callers drop it.
    case cancelled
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

    /// GET a JSON array, skipping elements that fail to decode.
    func getLossy<T: Decodable & Sendable>(_ element: T.Type, from url: URL) async throws(NexusError) -> [T] {
        try await get(LossyArray<T>.self, from: url).elements
    }

    /// POST for a JSON array, skipping elements that fail to decode.
    func postLossy<Body: Encodable, T: Decodable & Sendable>(_ element: T.Type, to url: URL, body: Body) async throws(NexusError) -> [T] {
        try await post(LossyArray<T>.self, to: url, body: body).elements
    }

    private func send<T: Decodable>(_ request: URLRequest, decoding type: T.Type) async throws(NexusError) -> T {
        let data: Data
        let response: HTTPURLResponse
        do {
            (data, response) = try await http.data(for: request)
        } catch {
            // `URLSession` reports a cancelled task as `URLError.cancelled`; that is the caller leaving, not
            // the network failing.
            if error is CancellationError || (error as? URLError)?.code == .cancelled { throw NexusError.cancelled }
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

/// Decodes a JSON array element by element, dropping entries that fail to decode instead of
/// failing the whole response. One malformed post, user or file record must not blank a page.
struct LossyArray<Element: Decodable & Sendable>: Decodable, Sendable {
    let elements: [Element]

    init(from decoder: any Decoder) throws {
        var container = try decoder.unkeyedContainer()
        var elements: [Element] = []
        while !container.isAtEnd {
            if let element = try? container.decode(Element.self) {
                elements.append(element)
            } else {
                _ = try? container.decode(AnyJSONValue.self)
            }
        }
        self.elements = elements
    }

    /// Consumes one arbitrary JSON value so the container advances past a bad element.
    private struct AnyJSONValue: Decodable {
        init(from decoder: any Decoder) throws {
            let container = try decoder.singleValueContainer()
            if container.decodeNil() { return }
            if (try? container.decode(Bool.self)) != nil { return }
            if (try? container.decode(Double.self)) != nil { return }
            if (try? container.decode(String.self)) != nil { return }
            if (try? container.decode([AnyJSONValue].self)) != nil { return }
            _ = try container.decode([String: AnyJSONValue].self)
        }
    }
}
