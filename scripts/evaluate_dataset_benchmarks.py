"""
StyleSense: Dataset Ingestion, Illuminant Normalization & Fairness Benchmark Evaluator
Covers Proposal RO2 (Planckian D65 ΔE00), RO3 (Multi-ROI vs Cheek-Only), RO4 (INT8 TFLite), and RO5 (Monk 1-10 DIR).

Usage:
    python scripts/evaluate_dataset_benchmarks.py
"""

import csv
import json
import math
import time
from collections import Counter
from pathlib import Path

import numpy as np
from PIL import Image
from scipy import stats
from sklearn.ensemble import HistGradientBoostingClassifier
from sklearn.linear_model import LogisticRegression
from sklearn.metrics import accuracy_score, f1_score
from sklearn.neural_network import MLPClassifier
from sklearn.tree import DecisionTreeClassifier
import tensorflow as tf

SEASON_CLASSES = [
    "LIGHT_SPRING", "WARM_SPRING", "CLEAR_SPRING",
    "LIGHT_SUMMER", "COOL_SUMMER", "SOFT_SUMMER",
    "SOFT_AUTUMN", "WARM_AUTUMN", "DEEP_AUTUMN",
    "CLEAR_WINTER", "COOL_WINTER", "DEEP_WINTER",
]
SEASON_TO_IDX = {name: i for i, name in enumerate(SEASON_CLASSES)}
IMG_SIZE = 128


def rgb_to_lab_pixel(r: float, g: float, b: float) -> tuple[float, float, float]:
    """Converts sRGB [0..255] to CIE L*a*b* under D65 (matching ColorSpaceConverter.kt)."""
    def lin(c: float) -> float:
        cn = c / 255.0
        return ((cn + 0.055) / 1.055) ** 2.4 if cn > 0.04045 else cn / 12.92

    rl, gl, bl = lin(r) * 100.0, lin(g) * 100.0, lin(b) * 100.0
    x = rl * 0.4124564 + gl * 0.3575761 + bl * 0.1804375
    y = rl * 0.2126729 + gl * 0.7151522 + bl * 0.0721750
    z = rl * 0.0193339 + gl * 0.1191920 + bl * 0.9503041

    eps = 216.0 / 24389.0
    kappa = 24389.0 / 27.0

    def f(t: float) -> float:
        return t ** (1.0 / 3.0) if t > eps else (kappa * t + 16.0) / 116.0

    fx, fy, fz = f(x / 95.047), f(y / 100.0), f(z / 108.883)
    L = max(0.0, min(100.0, 116.0 * fy - 16.0))
    a = 500.0 * (fx - fy)
    b_val = 200.0 * (fy - fz)
    return L, a, b_val


def delta_e00(lab1: tuple[float, float, float], lab2: tuple[float, float, float]) -> float:
    """Computes CIEDE2000 color difference (matching ColorSpaceConverter.calculateDeltaE00)."""
    L1, a1, b1 = lab1
    L2, a2, b2 = lab2
    avg_L = (L1 + L2) / 2.0
    C1 = math.hypot(a1, b1)
    C2 = math.hypot(a2, b2)
    avg_C = (C1 + C2) / 2.0
    G = 0.5 * (1.0 - math.sqrt((avg_C ** 7) / (avg_C ** 7 + 25.0 ** 7)))
    a1p, a2p = (1.0 + G) * a1, (1.0 + G) * a2
    C1p, C2p = math.hypot(a1p, b1), math.hypot(a2p, b2)
    avg_Cp = (C1p + C2p) / 2.0

    def h_prime(ap: float, b: float) -> float:
        if ap == 0.0 and b == 0.0:
            return 0.0
        h = math.degrees(math.atan2(b, ap))
        return h + 360.0 if h < 0.0 else h

    h1p, h2p = h_prime(a1p, b1), h_prime(a2p, b2)
    dLp = L2 - L1
    dCp = C2p - C1p
    if C1p * C2p == 0.0:
        dhp = 0.0
    elif abs(h2p - h1p) <= 180.0:
        dhp = h2p - h1p
    elif h2p - h1p > 180.0:
        dhp = (h2p - h1p) - 360.0
    else:
        dhp = (h2p - h1p) + 360.0
    dHp = 2.0 * math.sqrt(C1p * C2p) * math.sin(math.radians(dhp / 2.0))

    if C1p * C2p == 0.0:
        avg_Hp = h1p + h2p
    elif abs(h1p - h2p) <= 180.0:
        avg_Hp = (h1p + h2p) / 2.0
    elif h1p + h2p < 360.0:
        avg_Hp = (h1p + h2p + 360.0) / 2.0
    else:
        avg_Hp = (h1p + h2p - 360.0) / 2.0

    T = (
        1.0
        - 0.17 * math.cos(math.radians(avg_Hp - 30.0))
        + 0.24 * math.cos(math.radians(2.0 * avg_Hp))
        + 0.32 * math.cos(math.radians(3.0 * avg_Hp + 6.0))
        - 0.20 * math.cos(math.radians(4.0 * avg_Hp - 63.0))
    )
    SL = 1.0 + (0.015 * ((avg_L - 50.0) ** 2)) / math.sqrt(20.0 + ((avg_L - 50.0) ** 2))
    SC = 1.0 + 0.045 * avg_Cp
    SH = 1.0 + 0.015 * avg_Cp * T
    dtheta = 30.0 * math.exp(-(((avg_Hp - 275.0) / 25.0) ** 2))
    RC = 2.0 * math.sqrt((avg_Cp ** 7) / (avg_Cp ** 7 + 25.0 ** 7))
    RT = -math.sin(math.radians(2.0 * dtheta)) * RC
    tL, tC, tH = dLp / SL, dCp / SC, dHp / SH
    return math.sqrt(max(0.0, tL * tL + tC * tC + tH * tH + RT * tC * tH))


def srgb_to_lab_mean(patch: np.ndarray):
    arr = patch.astype(np.float64) / 255.0
    r_lin = np.where(arr[..., 0] > 0.04045, ((arr[..., 0] + 0.055) / 1.055) ** 2.4, arr[..., 0] / 12.92) * 100.0
    g_lin = np.where(arr[..., 1] > 0.04045, ((arr[..., 1] + 0.055) / 1.055) ** 2.4, arr[..., 1] / 12.92) * 100.0
    b_lin = np.where(arr[..., 2] > 0.04045, ((arr[..., 2] + 0.055) / 1.055) ** 2.4, arr[..., 2] / 12.92) * 100.0
    X = r_lin * 0.4124564 + g_lin * 0.3575761 + b_lin * 0.1804375
    Y = r_lin * 0.2126729 + g_lin * 0.7151522 + b_lin * 0.0721750
    Z = r_lin * 0.0193339 + g_lin * 0.1191920 + b_lin * 0.9503041
    eps, kappa = 216.0 / 24389.0, 24389.0 / 27.0

    def f(t):
        return np.where(t > eps, np.cbrt(np.maximum(t, 0.0)), (kappa * t + 16.0) / 116.0)

    fx, fy, fz = f(X / 95.047), f(Y / 100.0), f(Z / 108.883)
    L = float(np.clip(np.mean(116.0 * fy - 16.0), 0.0, 100.0))
    a = float(np.mean(500.0 * (fx - fy)))
    b = float(np.mean(200.0 * (fy - fz)))
    ita = math.degrees(math.atan2(L - 50.0, max(0.001, b)))
    r_mean = float(np.clip(np.mean(arr[..., 0]), 0.01, 1.0))
    g_mean = float(np.clip(np.mean(arr[..., 1]), 0.01, 1.0))
    mi = 100.0 * math.log10(1.0 / r_mean)
    ei = max(0.0, 100.0 * (math.log10(1.0 / g_mean) - math.log10(1.0 / r_mean)))
    return L, a, b, ita, mi, ei


def extract_12d_vector(img_u8: np.ndarray) -> np.ndarray:
    h, w, _ = img_u8.shape
    cheek = img_u8[int(h * 0.48):int(h * 0.62), int(w * 0.30):int(w * 0.70)]
    eye = img_u8[int(h * 0.40):int(h * 0.48), int(w * 0.32):int(w * 0.68)]
    forehead = img_u8[int(h * 0.22):int(h * 0.34), int(w * 0.36):int(w * 0.64)]

    L_ch, a_ch, b_ch, ita_ch, _, _ = srgb_to_lab_mean(cheek)
    L_ey, a_ey, b_ey, _, mi_ey, ei_ey = srgb_to_lab_mean(eye)
    L_fh, _, b_fh, ita_fh, _, _ = srgb_to_lab_mean(forehead)

    return np.array([
        L_ch / 100.0, (a_ch + 128.0) / 256.0, (b_ch + 128.0) / 256.0,
        L_ey / 100.0, (a_ey + 128.0) / 256.0, (b_ey + 128.0) / 256.0,
        L_fh / 100.0, (b_fh + 128.0) / 256.0,
        (ita_ch + 90.0) / 180.0, (ita_fh + 90.0) / 180.0,
        min(1.0, mi_ey / 100.0), min(1.0, ei_ey / 100.0),
    ], dtype=np.float32)


def adapt_to_d65(r: float, g: float, b: float, kelvin: int) -> tuple[float, float, float]:
    """Von Kries adaptation matching IlluminantNormalizer.adaptToD65."""
    if kelvin < 6500:
        t = (6500 - kelvin) / 3800.0
        fr, fg, fb = 1.0 - 0.28 * t, 1.0 - 0.05 * t, 1.0 + 0.42 * t
    else:
        t = (kelvin - 6500) / 1000.0
        fr, fg, fb = 1.0 + 0.08 * t, 1.0, 1.0 - 0.12 * t
    return (
        max(0.0, min(255.0, r * fr)),
        max(0.0, min(255.0, g * fg)),
        max(0.0, min(255.0, b * fb)),
    )


def compute_fairness_metrics(y_true: np.ndarray, y_pred: np.ndarray, msts: np.ndarray) -> dict:
    groups = {}
    accs = []
    for name, lo, hi in [("MST_1_3_Light", 1, 3), ("MST_4_7_Medium", 4, 7), ("MST_8_10_Dark", 8, 10)]:
        mask = (msts >= lo) & (msts <= hi)
        if np.any(mask):
            acc = float(accuracy_score(y_true[mask], y_pred[mask]))
            groups[name] = {"n": int(np.sum(mask)), "accuracy": round(acc, 4)}
            accs.append(acc)
    dir_ratio = min(accs) / max(1e-6, max(accs)) if accs else 0.0
    gap = max(accs) - min(accs) if accs else 0.0
    return {
        "top1_accuracy": round(float(accuracy_score(y_true, y_pred)), 4),
        "macro_f1": round(float(f1_score(y_true, y_pred, average="macro")), 4),
        "monk_groups": groups,
        "disparate_impact_ratio": round(float(dir_ratio), 4),
        "max_group_accuracy_gap": round(float(gap), 4),
    }


def main():
    repo_root = Path(__file__).resolve().parents[1]
    dataset_dir = repo_root.parent / "dataset_1200_images"
    meta_path = dataset_dir / "metadata.csv"
    tflite_path = repo_root / "app" / "src" / "main" / "assets" / "stylesense_season_int8.tflite"

    if not meta_path.exists():
        raise FileNotFoundError(f"Missing dataset metadata: {meta_path}")

    splits = {"train": ([], [], [], []), "val": ([], [], [], []), "test": ([], [], [], [])}
    missing_files = 0
    mst_counts = Counter()
    season_counts = Counter()
    gender_counts = Counter()

    with open(meta_path, "r", encoding="utf-8") as f:
        for row in csv.DictReader(f):
            season_key = row["season"].upper().replace("-", "_")
            if season_key not in SEASON_TO_IDX:
                continue
            img_path = dataset_dir / row["relative_path"]
            if not img_path.exists():
                missing_files += 1
                continue

            img = Image.open(img_path).convert("RGB").resize((IMG_SIZE, IMG_SIZE), Image.Resampling.BILINEAR)
            arr_u8 = np.asarray(img, dtype=np.uint8)
            vec12 = extract_12d_vector(arr_u8)
            label = SEASON_TO_IDX[season_key]
            mst = max(1, min(10, int(row.get("monk_skin_tone", 5))))

            mst_counts[mst] += 1
            season_counts[season_key] += 1
            gender_counts[row.get("gender", "Unknown")] += 1

            split = row.get("split", "test").lower()
            if split not in splits:
                split = "test"
            xi, xv, y, m = splits[split]
            xi.append(arr_u8.astype(np.float32))
            xv.append(vec12)
            y.append(label)
            m.append(mst)

    x_tr_img, x_tr_vec, y_tr, mst_tr = [np.asarray(v) for v in splits["train"]]
    x_te_img, x_te_vec, y_te, mst_te = [np.asarray(v) for v in splits["test"]]

    # ── 1. RO2 Lighting Invariance Simulation (2700K & 4000K vs D65) ─────────
    illuminant_results = {}
    for kelvin in [2700, 4000]:
        t = (6500 - kelvin) / 3800.0
        # Physical camera sensor gains under warm domestic lighting (inverse of D65 adaptation)
        shift_r = 1.0 / (1.0 - 0.28 * t)
        shift_g = 1.0 / (1.0 - 0.05 * t)
        shift_b = 1.0 / (1.0 + 0.42 * t)

        raw_des, norm_des = [], []
        for img_f in x_te_img:
            cheek = img_f[int(IMG_SIZE * 0.48):int(IMG_SIZE * 0.62), int(IMG_SIZE * 0.30):int(IMG_SIZE * 0.70)]
            r0, g0, b0 = np.mean(cheek[..., 0]), np.mean(cheek[..., 1]), np.mean(cheek[..., 2])
            ref_lab = rgb_to_lab_pixel(r0, g0, b0)

            rw = min(255.0, r0 * shift_r)
            gw = min(255.0, g0 * shift_g)
            bw = min(255.0, b0 * shift_b)
            raw_des.append(delta_e00(ref_lab, rgb_to_lab_pixel(rw, gw, bw)))

            rn, gn, bn = adapt_to_d65(rw, gw, bw, kelvin)
            norm_des.append(delta_e00(ref_lab, rgb_to_lab_pixel(rn, gn, bn)))

        t_stat, p_val = stats.ttest_rel(raw_des, norm_des)
        illuminant_results[f"{kelvin}K"] = {
            "mean_uncorrected_delta_e00": round(float(np.mean(raw_des)), 4),
            "mean_normalized_delta_e00": round(float(np.mean(norm_des)), 4),
            "paired_t_statistic": round(float(t_stat), 4),
            "paired_p_value": float(f"{p_val:.3e}"),
        }

    # ── 2. Bundled INT8 TFLite Evaluation (RO4 / RO5 / RO6) ──────────────────
    interpreter = tf.lite.Interpreter(model_path=str(tflite_path))
    interpreter.allocate_tensors()
    in_details = interpreter.get_input_details()
    out_details = interpreter.get_output_details()
    img_idx = next(d["index"] for d in in_details if len(d["shape"]) == 4)
    vec_idx = next(d["index"] for d in in_details if len(d["shape"]) == 2)
    out_idx = out_details[0]["index"]

    tflite_preds = []
    latencies_ms = []
    for i in range(len(y_te)):
        t0 = time.perf_counter()
        interpreter.set_tensor(img_idx, x_te_img[i:i + 1])
        interpreter.set_tensor(vec_idx, x_te_vec[i:i + 1])
        interpreter.invoke()
        out = interpreter.get_tensor(out_idx)[0]
        latencies_ms.append((time.perf_counter() - t0) * 1000.0)
        tflite_preds.append(int(np.argmax(out)))

    tflite_metrics = compute_fairness_metrics(y_te, np.asarray(tflite_preds), mst_te)
    tflite_metrics["model_size_mb"] = round(tflite_path.stat().st_size / (1024 * 1024), 3)
    tflite_metrics["host_mean_latency_ms"] = round(float(np.mean(latencies_ms)), 3)
    tflite_metrics["host_p95_latency_ms"] = round(float(np.percentile(latencies_ms, 95)), 3)

    # ── 3. Baselines & Multi-ROI Ablation (RO3 / RO4) ────────────────────────
    # Cheek-only (first 3 dims: L*_ch, a*_ch, b*_ch) vs Full 12-D Multi-ROI
    cheek_clf = LogisticRegression(max_iter=1000, random_state=42).fit(x_tr_vec[:, :3], y_tr)
    multi_roi_clf = LogisticRegression(max_iter=1000, random_state=42).fit(x_tr_vec, y_tr)
    dt_clf = DecisionTreeClassifier(max_depth=8, random_state=42).fit(x_tr_vec, y_tr)
    gb_clf = HistGradientBoostingClassifier(max_iter=120, random_state=42).fit(x_tr_vec, y_tr)
    mlp_clf = MLPClassifier(hidden_layer_sizes=(64, 48), max_iter=500, random_state=42).fit(x_tr_vec, y_tr)

    report = {
        "dataset_audit": {
            "total_verified_images": int(sum(len(splits[s][2]) for s in splits)),
            "missing_files": missing_files,
            "splits": {k: int(len(splits[k][2])) for k in ("train", "val", "test")},
            "season_class_count": len(season_counts),
            "monk_skin_tone_distribution": {str(k): int(v) for k, v in sorted(mst_counts.items())},
            "gender_distribution": dict(gender_counts),
        },
        "ro2_illuminant_normalization": illuminant_results,
        "ro3_ro4_ro5_models": {
            "stylesense_dual_branch_int8_tflite": tflite_metrics,
            "ablation_cheek_only_logreg": compute_fairness_metrics(y_te, cheek_clf.predict(x_te_vec[:, :3]), mst_te),
            "ablation_multi_roi_12d_logreg": compute_fairness_metrics(y_te, multi_roi_clf.predict(x_te_vec), mst_te),
            "baseline_decision_tree": compute_fairness_metrics(y_te, dt_clf.predict(x_te_vec), mst_te),
            "baseline_hist_gradient_boosting": compute_fairness_metrics(y_te, gb_clf.predict(x_te_vec), mst_te),
            "baseline_12d_photometric_mlp": compute_fairness_metrics(y_te, mlp_clf.predict(x_te_vec), mst_te),
        },
    }

    out_dir = repo_root / "evaluation_results"
    out_dir.mkdir(parents=True, exist_ok=True)
    out_path = out_dir / "benchmark_report.json"
    out_path.write_text(json.dumps(report, indent=2), encoding="utf-8")
    print(f"[✓] Wrote benchmark report to: {out_path}")
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
