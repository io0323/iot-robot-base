import Foundation

/// 仮想の部屋。車輪が動いたかは、アプリの表示ではなく、ここで確かめる。
struct VirtualRoom {
    private static let base = URL(string: "http://localhost:8090")!

    static func reset(scenario: String) throws {
        try request("scenario", body: ["name": scenario])
    }

    static func fault(_ command: String) throws {
        try request("faults", body: ["command": command])
    }

    /// 速い方の車輪の速さ（m/s）。
    static func wheelSpeed() throws -> Double {
        let state = try JSONSerialization.jsonObject(with: request("state")) as? [String: Any]
        guard let left = state?["left_mps"] as? Double, let right = state?["right_mps"] as? Double else {
            throw URLError(.cannotParseResponse)
        }
        return max(abs(left), abs(right))
    }

    @discardableResult
    private static func request(_ path: String, body: [String: String]? = nil) throws -> Data {
        var request = URLRequest(url: base.appendingPathComponent(path), timeoutInterval: 10)
        if let body {
            request.httpMethod = "POST"
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            request.httpBody = try JSONSerialization.data(withJSONObject: body)
        }
        var result: Result<Data, Error> = .failure(URLError(.timedOut))
        let done = DispatchSemaphore(value: 0)
        URLSession.shared.dataTask(with: request) { data, response, error in
            if let data, let status = (response as? HTTPURLResponse)?.statusCode, (200..<300).contains(status) {
                result = .success(data)
            } else {
                result = .failure(error ?? URLError(.badServerResponse))
            }
            done.signal()
        }.resume()
        done.wait()
        return try result.get()
    }
}

/// 指で押している間、試験の処理は止まる。その間の車輪の速さを、別のスレッドで調べ続ける。
final class WheelRecorder {
    private let queue = DispatchQueue(label: "wheels")
    private let lock = NSLock()
    private var speeds: [Double] = []
    private var running = true

    init() {
        queue.async { [self] in
            while lock.withLock({ running }) {
                if let speed = try? VirtualRoom.wheelSpeed() {
                    lock.withLock { speeds.append(speed) }
                }
                Thread.sleep(forTimeInterval: 0.05)
            }
        }
    }

    /// 調べるのをやめ、いちばん速かったときの値を返す。
    func stop() -> Double {
        lock.withLock { running = false }
        queue.sync {}
        return lock.withLock { speeds.max() ?? 0 }
    }
}
