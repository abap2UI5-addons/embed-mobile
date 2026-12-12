# embed-mobile

PoC: running abap2UI5 apps on iOS and Android in a **generic native shell**
built for the SAP mobile stack (SAP Mobile Services + SAP BTP SDK), with the
UI rendered by the regular abap2UI5 frontend in a WebView and native device
features exposed through a small JS bridge. This is a **source** repository
in the abap2UI5 ecosystem, for developers who want to try abap2UI5 apps on
a phone. The code is edited here and checked by CI. It is a proof of
concept with no releases, not a product.

**Start here: [PLAN.md](PLAN.md)** — goals, architecture, phases, risks.

## Layout

| Directory | Content |
|-----------|---------|
| [`bridge/`](bridge/) | Bridge contract v1 + shared JS shim (source of truth) + contract tests |
| [`android/`](android/) | Android shell — WebView, ZXing scan, QR onboarding, app lock, FCM push, managed config |
| [`ios/`](ios/) | iOS shell — WKWebView, VisionKit scan, app lock, APNs push, managed config (XcodeGen) |
| [`abap/`](abap/) | `src/`: sample app (abapGit-installable, scans through `z2ui5_cci.cc.NativeBridgeScan` of [custom-controls](https://github.com/abap2UI5-addons/custom-controls), which has to be installed first); `push/`: Mobile Services push client, installed by hand (ABAP Cloud only) |
| [`docs/`](docs/) | [Distribution & hardening](docs/DISTRIBUTION.md), [device test runbook](docs/TESTING.md), [detailed open-work plan](docs/NEXT_STEPS.md) |

## Installing the sample app

The sample app `z2ui5_cl_mobile_poc` scans through the control
`z2ui5_cci.cc.NativeBridgeScan` of
[custom-controls](https://github.com/abap2UI5-addons/custom-controls).
Install abap2UI5, then custom-controls in a version with
`z2ui5_cl_cci_native_scan` (from 2026-12-12 on), then this repository -
without custom-controls the sample's view does not load. Until 2026-12 the
control was `z2ui5.cc.NativeBridgeScan` of the abap2UI5 frontend; it moved
to custom-controls with the same attributes and events, so an app of your
own changes `xmlns:z2ui5="z2ui5.cc"` to `xmlns:z2ui5_cci="z2ui5_cci.cc"` and
the prefix of the element, nothing else. The runbook is
[docs/TESTING.md](docs/TESTING.md).

## Limitations

Status: **Phases 0–4 implemented in PoC scope** (see the status table in
PLAN.md). What still needs external accounts: the BTP SDK onboarding flow
(SAP repositories), and push activation (Firebase project, APNs key, Mobile
Services credentials). Online-only by design: abap2UI5 is a server-roundtrip
architecture, offline sync is explicitly out of scope.

## Development

What each workflow checks, and how to run the same locally, is in
[CONTRIBUTING.md](CONTRIBUTING.md); the device runbook is
[docs/TESTING.md](docs/TESTING.md).

## Contributing

Issues and pull requests are welcome - see [CONTRIBUTING.md](CONTRIBUTING.md).
Read [AGENTS.md](AGENTS.md) first: it holds the scope of the proof of concept
and the rules for the bridge and the two shells.

## License

MIT - see [LICENSE](LICENSE).
