import AVFoundation
import WebRTC

struct CameraConfig: Equatable {
    var front: Bool
    var torch: Bool
    var boost: Bool
}

/** The camera of the baby phone. An iPhone lets it run only while the app is on the screen. */
final class Camera {
    static let width = 1024, height = 768

    private let capturer: RTCCameraVideoCapturer
    private var config: CameraConfig?
    private var device: AVCaptureDevice?
    private var observers: [NSObjectProtocol] = []

    /** [onFailed]: on the main queue, when the system has taken the camera away. */
    init(source: RTCVideoSource, onFailed: @escaping () -> Void) {
        capturer = RTCCameraVideoCapturer(delegate: source)
        for name in [AVCaptureSession.runtimeErrorNotification, AVCaptureSession.wasInterruptedNotification] {
            observers.append(NotificationCenter.default.addObserver(forName: name, object: capturer.captureSession, queue: .main) { _ in onFailed() })
        }
    }

    func set(_ new: CameraConfig) {
        if new == config { return }
        let restart = config == nil || config?.front != new.front || config?.boost != new.boost
        config = new
        if restart { start(new) } else { light(new.torch) }
    }

    private func start(_ c: CameraConfig) {
        let position: AVCaptureDevice.Position = c.front ? .front : .back
        let all = RTCCameraVideoCapturer.captureDevices()
        guard let d = all.first(where: { $0.position == position }) ?? all.first else { return Diag.log("no camera") }
        device = d
        // A slow picture gathers more light.
        let fps = c.boost ? 10 : 20
        let formats = RTCCameraVideoCapturer.supportedFormats(for: d)
        func distance(_ f: AVCaptureDevice.Format) -> Int {
            let size = CMVideoFormatDescriptionGetDimensions(f.formatDescription)
            let w = Int(size.width), h = Int(size.height)
            // Sensors are 4:3. A wider picture only loses its upper and lower edge, where the child's head or feet may be.
            // But if the camera offers only tiny pictures in 4:3, a wide one is better.
            return abs(w - Camera.width) + abs(h - Camera.height) + (abs(w * 3 - h * 4) > h / 10 ? 300 : 0)
        }
        guard let format = formats.min(by: { distance($0) < distance($1) }) else { return Diag.log("no camera format") }
        capturer.startCapture(with: d, format: format, fps: fps) { [weak self] error in
            if let error = error { return Diag.log("camera: \((error as NSError).code)") }
            DispatchQueue.main.async {
                guard let s = self, s.device === d, let now = s.config else { return }
                if (try? d.lockForConfiguration()) != nil {
                    if d.isLowLightBoostSupported { d.automaticallyEnablesLowLightBoostWhenAvailable = now.boost }
                    d.unlockForConfiguration()
                }
                s.light(now.torch)
            }
        }
    }

    private func light(_ on: Bool) {
        guard let d = device, d.hasTorch, d.isTorchAvailable, (try? d.lockForConfiguration()) != nil else { return }
        if on { try? d.setTorchModeOn(level: 0.3) } else { d.torchMode = .off } // enough to see, not enough to wake
        d.unlockForConfiguration()
    }

    func dispose() {
        observers.forEach(NotificationCenter.default.removeObserver)
        observers = []
        light(false)
        device = nil
        capturer.stopCapture()
    }
}

/** Looks at the picture of the baby phone twice per second. */
final class MotionSink: NSObject, RTCVideoRenderer {
    /** A small grey picture, see [MotionDetector]. Called on a video thread. */
    var onImage: (([Int]) -> Void)?
    private var last: Int64 = 0
    /** When the camera has delivered something. */
    let seen = Moment()

    func setSize(_ size: CGSize) {}

    func renderFrame(_ frame: RTCVideoFrame?) {
        guard let frame = frame else { return }
        let now = monotonicMs()
        seen.set(now)
        guard let handler = onImage else { return }
        if now - last < 500 { return }
        last = now
        let yuv = frame.buffer.toI420()
        let w = Int(yuv.width), h = Int(yuv.height), stride = Int(yuv.strideY)
        if w < MotionDetector.width * 4 || h < MotionDetector.height * 4 { return }
        let y = yuv.dataY
        var result = [Int](repeating: 0, count: MotionDetector.width * MotionDetector.height)
        // Sixteen points of every field.
        for row in 0..<(MotionDetector.height * 4) {
            let py = (row * h) / (MotionDetector.height * 4)
            for col in 0..<(MotionDetector.width * 4) {
                let px = (col * w) / (MotionDetector.width * 4)
                result[row / 4 * MotionDetector.width + col / 4] += Int(y[py * stride + px])
            }
        }
        for i in result.indices { result[i] /= 16 }
        handler(result)
    }
}
