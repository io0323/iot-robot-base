import RobotBaseShared
import UIKit

final class SceneDelegate: UIResponder, UIWindowSceneDelegate {
    var window: UIWindow?
    private var cover: UIView?

    private var robotBase: RobotBase? {
        (UIApplication.shared.delegate as? AppDelegate)?.robotBase
    }

    func scene(
        _ scene: UIScene,
        willConnectTo session: UISceneSession,
        options connectionOptions: UIScene.ConnectionOptions
    ) {
        guard let scene = scene as? UIWindowScene, let robotBase else { return }
        let window = UIWindow(windowScene: scene)
        window.rootViewController = RootViewController(robotBase: robotBase)
        window.makeKeyAndVisible()
        self.window = window
    }

    func sceneDidBecomeActive(_ scene: UIScene) {
        robotBase?.onForeground()
    }

    /// 通知の画面を引き出しただけでも届く。見えない間に操縦が続かないよう、背面に回るのを待たずに終える。
    func sceneWillResignActive(_ scene: UIScene) {
        robotBase?.onBackground()
    }

    /// OS は背面に回った画面を写し、アプリの切り替え用にファイルで残す。家の映像と写真を写させない。
    func sceneDidEnterBackground(_ scene: UIScene) {
        guard let window, cover == nil else { return }
        let cover = UIView(frame: window.bounds)
        cover.backgroundColor = .systemBackground
        cover.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        window.addSubview(cover)
        self.cover = cover
    }

    func sceneWillEnterForeground(_ scene: UIScene) {
        cover?.removeFromSuperview()
        cover = nil
    }
}
