import SwiftUI
import VisionKit
struct ScannerView: View {
  @Environment(\.dismiss) private var dismiss
  let onScan: (String) -> Void
  @MainActor
  static var isSupported: Bool { DataScannerViewController.isSupported && DataScannerViewController.isAvailable }
  var body: some View {
    NavigationStack {
      Group {
        if ScannerView.isSupported {
          ScannerController { text in
            onScan(text)
            dismiss()
          }
          .ignoresSafeArea()
        } else {
          DSEmptyState(
            icon: .scanQrCode,
            title: "No scanner on this device",
            detail: "This device cannot read a code (no camera, or older than A12). Type or paste the token instead."
          )
          .padding(.horizontal, DS.Metric.contentInset).padding(.vertical, DS.Space.l)
          .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading).dsCanvas()
        }
      }
      .navigationTitle("Scan pairing code").navigationBarTitleDisplayMode(.inline)
      .toolbar {
        ToolbarItem(placement: .cancellationAction) {
          Button("Cancel") { dismiss() }
        }
      }
    }
  }
}
private struct ScannerController: UIViewControllerRepresentable {
  let onScan: (String) -> Void
  func makeUIViewController(context: Context) -> DataScannerViewController {
    let controller = DataScannerViewController(
      recognizedDataTypes: [.barcode(symbologies: [.qr])],
      qualityLevel: .balanced,
      recognizesMultipleItems: false,
      isHighFrameRateTrackingEnabled: false,
      isHighlightingEnabled: true
    )
    controller.delegate = context.coordinator
    try? controller.startScanning()
    return controller
  }
  func updateUIViewController(_ controller: DataScannerViewController, context: Context) {
    if !controller.isScanning { try? controller.startScanning() }
  }
  func makeCoordinator() -> Coordinator { Coordinator(onScan: onScan) }
  @MainActor
  final class Coordinator: NSObject, DataScannerViewControllerDelegate {
    private let onScan: (String) -> Void
    private var handled = false
    init(onScan: @escaping (String) -> Void) { self.onScan = onScan }
    func dataScanner(_ scanner: DataScannerViewController, didAdd addedItems: [RecognizedItem], allItems: [RecognizedItem]) {
      guard !handled else { return }
      for item in addedItems {
        guard case .barcode(let barcode) = item, let payload = barcode.payloadStringValue else { continue }
        handled = true
        onScan(payload)
        return
      }
    }
  }
}
