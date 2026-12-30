import RobotBaseShared
import UIKit

/// 共通の画面を入れ、OS が画面の入れ物にだけ尋ねることに答える。
final class RootViewController: UIViewController, ScreenHost {
    private let robotBase: RobotBase
    private var landscape = false

    init(robotBase: RobotBase) {
        self.robotBase = robotBase
        super.init(nibName: nil, bundle: nil)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("storyboard は使わない")
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        let content = robotBase.makeViewController(host: self)
        addChild(content)
        content.view.frame = view.bounds
        content.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        view.addSubview(content.view)
        content.didMove(toParent: self)
    }

    override var supportedInterfaceOrientations: UIInterfaceOrientationMask {
        if landscape {
            return .landscape
        }
        return traitCollection.userInterfaceIdiom == .pad ? .all : .allButUpsideDown
    }

    /// 操縦中に、画面の端の操作を1回目では受け付けない。スティックの指と、ぶつからないようにする。
    override var preferredScreenEdgesDeferringSystemGestures: UIRectEdge {
        landscape ? .all : []
    }

    func setLandscape(landscape: Bool) {
        guard landscape != self.landscape else { return }
        self.landscape = landscape
        setNeedsUpdateOfScreenEdgesDeferringSystemGestures()
        setNeedsUpdateOfSupportedInterfaceOrientations()
        // 対応する向きを広げただけでは、OS は横向きのまま残す
        let phone = traitCollection.userInterfaceIdiom == .phone
        let wanted: UIInterfaceOrientationMask = !landscape && phone ? .portrait : supportedInterfaceOrientations
        // iPad の画面の分割では断られる。そのままの向きで使えるので、何もしない
        view.window?.windowScene?.requestGeometryUpdate(.iOS(interfaceOrientations: wanted)) { _ in }
    }
}
