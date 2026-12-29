#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APP_ID="com.financier.app"
REPORT_BASE="${ROOT_DIR}/perf_demo_reports"
ADB_BIN="${ADB_BIN:-$(command -v adb || echo "${HOME}/Android/Sdk/platform-tools/adb")}"

usage() {
  cat <<'EOF'
Usage: ./scripts/measure_demo_perf.sh <mode> [options]

Modes:
  macro                Run Jetpack Macrobenchmark (:macrobenchmark:connectedBenchmarkBenchmarkAndroidTest)
                       on a USB-connected Android phone and generate JSON + Perfetto summary.
  live                 Reset frame counters, let you tap through screens on USB phone,
                       then capture JankStats (FinancierJank Logcat) + dumpsys gfxinfo + framestats.
  baseline             Generate AOT Baseline Profile (:app:generateBaselineProfile) via USB phone.
  audit                Run static XML/Overdraw/Asset/Adapter audit (scripts/audit_perf_static.py).

Options:
  -s, --serial SERIAL  Target a specific adb device serial.
  --variant VARIANT    For 'live' mode: benchmark (default, release speed) | debug | installed
  -h, --help           Show this help message.

Environment variables (optional for 'macro' mode):
  FINANCIER_DEMO_USER  Existing username to log in during benchmark setup (default: bench_demo)
  FINANCIER_DEMO_PASS  Password for FINANCIER_DEMO_USER
EOF
}

if [[ $# -eq 0 ]]; then
  usage
  exit 1
fi

MODE=""
SERIAL="${ANDROID_SERIAL:-}"
LIVE_VARIANT="benchmark"

while [[ $# -gt 0 ]]; do
  case "$1" in
    macro|live|baseline|audit)
      if [[ -n "$MODE" ]]; then
        echo "Error: Multiple modes specified." >&2
        exit 1
      fi
      MODE="$1"
      shift
      ;;
    -s|--serial)
      if [[ $# -lt 2 ]]; then
        echo "Error: Missing value for $1." >&2
        exit 1
      fi
      SERIAL="$2"
      shift 2
      ;;
    --variant)
      if [[ $# -lt 2 ]]; then
        echo "Error: Missing value for $1." >&2
        exit 1
      fi
      LIVE_VARIANT="$2"
      shift 2
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "Unknown argument: $1" >&2
      usage
      exit 1
      ;;
  esac
done

if [[ -z "$MODE" ]]; then
  usage
  exit 1
fi

if [[ ! -x "$ADB_BIN" ]]; then
  echo "Error: adb binary not found at $ADB_BIN" >&2
  exit 1
fi

pick_usb_device() {
  local raw_lines ready_usb ready_any
  raw_lines="$("$ADB_BIN" devices | awk 'NR>1 && NF>=2 {print $1 "\t" $2}')"
  if [[ -z "$raw_lines" ]]; then
    echo "Error: No Android device detected via adb." >&2
    echo "Connect phone via USB, enable Developer Options -> USB Debugging, and accept RSA prompt." >&2
    exit 1
  fi

  if [[ -n "$SERIAL" ]]; then
    local state
    state="$(echo "$raw_lines" | awk -v s="$SERIAL" '$1==s {print $2}')"
    if [[ "$state" != "device" ]]; then
      echo "Error: Device '$SERIAL' state is '${state:-missing}' (expected 'device')." >&2
      exit 1
    fi
    return
  fi

  if echo "$raw_lines" | grep -q $'\tunauthorized'; then
    echo "Error: Connected Android device is unauthorized. Unlock phone and tap 'Allow USB debugging'." >&2
    exit 1
  fi

  ready_usb="$(echo "$raw_lines" | awk '$2=="device" && $1 !~ /^emulator-/ {print $1}' | head -n1)"
  if [[ -n "$ready_usb" ]]; then
    SERIAL="$ready_usb"
    return
  fi

  ready_any="$(echo "$raw_lines" | awk '$2=="device" {print $1}' | head -n1)"
  if [[ -z "$ready_any" ]]; then
    echo "Error: No online adb device in 'device' state:" >&2
    echo "$raw_lines" >&2
    exit 1
  fi
  SERIAL="$ready_any"
}

adb_cmd() {
  "$ADB_BIN" -s "$SERIAL" "$@"
}

print_device_banner() {
  local model sdk_ver rel_ver
  model="$(adb_cmd shell getprop ro.product.model | tr -d '\r')"
  sdk_ver="$(adb_cmd shell getprop ro.build.version.sdk | tr -d '\r')"
  rel_ver="$(adb_cmd shell getprop ro.build.version.release | tr -d '\r')"
  echo "Target USB Device: ${model} (Android ${rel_ver}, API ${sdk_ver}, serial=${SERIAL})"
}

run_macro_mode() {
  pick_usb_device
  print_device_banner

  local stamp out_dir
  stamp="$(date +%Y%m%d_%H%M%S)"
  out_dir="${REPORT_BASE}/${stamp}_macro"
  mkdir -p "$out_dir"

  local gradle_args=(
    "--no-daemon"
    ":macrobenchmark:connectedBenchmarkBenchmarkAndroidTest"
  )
  if [[ -n "${FINANCIER_DEMO_USER:-}" ]]; then
    gradle_args+=("-Pandroid.testInstrumentationRunnerArguments.demo_user=${FINANCIER_DEMO_USER}")
  fi
  if [[ -n "${FINANCIER_DEMO_PASS:-}" ]]; then
    gradle_args+=("-Pandroid.testInstrumentationRunnerArguments.demo_pass=${FINANCIER_DEMO_PASS}")
  fi

  echo "Running Macrobenchmark on ${SERIAL}..."
  (
    cd "$ROOT_DIR"
    ANDROID_SERIAL="$SERIAL" ./gradlew "${gradle_args[@]}"
  ) 2>&1 | tee "${out_dir}/gradle_macro.log"

  local bench_out="${ROOT_DIR}/macrobenchmark/build/outputs/connected_android_test_additional_output"
  if [[ -d "$bench_out" ]]; then
    find "$bench_out" -type f \( -name '*benchmarkData.json' -o -name '*.perfetto-trace' \) -exec cp -f {} "$out_dir"/ \;
  fi

  python3 - "$out_dir" <<'PYEOF' | tee "${out_dir}/macro_summary.txt"
import glob
import json
import os
import sys

out_dir = sys.argv[1]
json_files = sorted(glob.glob(os.path.join(out_dir, "*benchmarkData.json")))
if not json_files:
    print("No benchmarkData.json found in", out_dir)
    sys.exit(0)

print(f"{'Class#Test':46} {'Metric':24} {'Min':>9} {'Median':>9} {'Max':>9}")
print("-" * 102)
for jf in json_files:
    with open(jf, "r", encoding="utf-8") as fh:
        data = json.load(fh)
    for b in data.get("benchmarks", []):
        name = f"{b.get('className', '').split('.')[-1]}#{b.get('name', '')}"
        for metric_name, vals in sorted(b.get("metrics", {}).items()):
            print(
                f"{name:46} {metric_name:24} "
                f"{vals.get('minimum', 0.0):9.2f} "
                f"{vals.get('median', 0.0):9.2f} "
                f"{vals.get('maximum', 0.0):9.2f}"
            )

traces = sorted(glob.glob(os.path.join(out_dir, "*.perfetto-trace")))
print("\nSaved reports directory:", out_dir)
print(f"Perfetto traces copied ({len(traces)}):")
for t in traces[:10]:
    print("  -", t)
PYEOF
}

run_live_mode() {
  pick_usb_device
  print_device_banner

  local stamp out_dir
  stamp="$(date +%Y%m%d_%H%M%S)"
  out_dir="${REPORT_BASE}/${stamp}_live"
  mkdir -p "$out_dir"

  case "$LIVE_VARIANT" in
    benchmark)
      echo "Installing :app benchmark variant (non-debuggable release performance)..."
      (cd "$ROOT_DIR" && ANDROID_SERIAL="$SERIAL" ./gradlew --no-daemon :app:installBenchmark)
      ;;
    debug)
      echo "Installing :app debug variant (includes Debug seeder data; has debuggable overhead)..."
      (cd "$ROOT_DIR" && ANDROID_SERIAL="$SERIAL" ./gradlew --no-daemon :app:installDebug)
      ;;
    installed)
      echo "Using already-installed ${APP_ID} on ${SERIAL}..."
      ;;
    *)
      echo "Error: Unknown --variant '$LIVE_VARIANT' (use benchmark | debug | installed)." >&2
      exit 1
      ;;
  esac

  adb_cmd logcat -c
  adb_cmd shell dumpsys gfxinfo "$APP_ID" reset >/dev/null 2>&1 || true
  adb_cmd shell monkey -p "$APP_ID" -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1 || true

  echo ""
  echo "=== Interactive USB Performance Capture Started ==="
  echo "1. Navigate through Login / Dashboard / Transactions / Services / Reports on your phone."
  echo "2. Scroll lists and switch tabs naturally for the demo."
  echo "3. Press ENTER here when finished to capture JankStats + dumpsys gfxinfo metrics..."
  read -r _

  adb_cmd logcat -d -s FinancierJank:I > "${out_dir}/jank_logcat.txt" || true
  adb_cmd shell dumpsys gfxinfo "$APP_ID" > "${out_dir}/gfxinfo_summary.txt" || true
  adb_cmd shell dumpsys gfxinfo "$APP_ID" framestats > "${out_dir}/gfxinfo_framestats.txt" || true

  {
    echo "=== Financier Live USB Performance Report (${stamp}) ==="
    adb_cmd shell dumpsys package "$APP_ID" | grep -E "versionName|versionCode|flags=" | head -n 5 || true
    echo ""
    echo "--- Per-Screen JankStats (Logcat tag: FinancierJank) ---"
    grep "SUMMARY screen=" "${out_dir}/jank_logcat.txt" || echo "(No FinancierJank SUMMARY lines emitted yet; switch tabs or background app briefly before pressing Enter.)"
    echo ""
    echo "--- System Frame Stats (dumpsys gfxinfo ${APP_ID}) ---"
    grep -E "Total frames rendered:|Janky frames:|50th percentile:|90th percentile:|95th percentile:|99th percentile:|Number Missed Vsync:|Number Slow UI thread:|Number Slow bitmap uploads:|Number Slow issue draw commands:" "${out_dir}/gfxinfo_summary.txt" || true
    echo ""
    echo "Raw files saved under: ${out_dir}"
  } | tee "${out_dir}/report_summary.txt"
}

run_baseline_mode() {
  pick_usb_device
  print_device_banner
  echo "Generating Baseline Profile (:app:generateBaselineProfile) on ${SERIAL}..."
  (
    cd "$ROOT_DIR"
    ANDROID_SERIAL="$SERIAL" ./gradlew --no-daemon :app:generateBaselineProfile
  )
}

run_audit_mode() {
  python3 "${ROOT_DIR}/scripts/audit_perf_static.py"
}

case "$MODE" in
  macro)    run_macro_mode ;;
  live)     run_live_mode ;;
  baseline) run_baseline_mode ;;
  audit)    run_audit_mode ;;
esac
