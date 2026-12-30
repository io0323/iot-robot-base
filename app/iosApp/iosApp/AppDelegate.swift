import RobotBaseShared
import UIKit

@main
final class AppDelegate: UIResponder, UIApplicationDelegate {
    /// 画面より長く、アプリと同じ間だけ持つ。画面を作り直しても、操縦の状態を二重に作らない。
    let robotBase = RobotBase()

    func application(
        _ application: UIApplication,
        didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]?
    ) -> Bool {
        true
    }
}
