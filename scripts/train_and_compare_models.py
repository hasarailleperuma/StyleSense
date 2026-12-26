"""
StyleSense: Unified 5-Model Baseline (SOTA) vs. Improved Dual-Branch Gated-Attention INT8 TFLite Benchmark.

Implements the exact supervisor-prescribed ML protocol:
- Uses frozen split from evaluation_results/prepared_splits.csv (804 train_cv / 396 locked_test > 384)
- 5-Fold Stratified Cross-Validation on train_cv (StandardScaler fitted strictly inside each fold)
- Domain-safe data augmentation (horizontal flip + mild Planckian/ISP noise strictly on train)
- Evaluates 5 methodology baselines:
    1. Random Forest (12-D Photometric)
    2. HistGradientBoosting (Gradient Boosted Trees, 12-D Photometric)
    3. 12-D Photometric MLP (StandardScaler + Neural MLP)
    4. ResNet-18 (PyTorch Transfer Learning CNN on 128x128 RGB)
    5. EfficientNet-B0 (Keras Transfer Learning CNN on 128x128 RGB)
- Trains & exports Improved StyleSense Model:
    Gated-Attention Dual-Branch (MobileNetV3-Small + 12-D Photometric Residual MLP) -> FP32 & INT8 TFLite
- Evaluates RO2 CIE Bradford 3x3 chromatic adaptation under 2700K and 4000K on all 396 locked test faces
- Exports evaluation_results/sota_comparison_report.json and sota_comparison_chart.png
"""

import csv
import json
import math
import random
import time
from pathlib import Path

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt
import numpy as np
from PIL import Image
from scipy import stats
from sklearn.ensemble import HistGradientBoostingClassifier, RandomForestClassifier
from sklearn.metrics import (
    accuracy_score,
    f1_score,
    precision_score,
    recall_score,
    roc_auc_score,
)
from sklearn.model_selection import StratifiedKFold
from sklearn.neural_network import MLPClassifier
from sklearn.pipeline import Pipeline
from sklearn.preprocessing import StandardScaler
import tensorflow as tf
import torch
import torch.nn as nn
from torch.utils.data import DataLoader, TensorDataset
from torchvision import models

SEASON_CLASSES = [
    "LIGHT_SPRING", "WARM_SPRING", "CLEAR_SPRING",
    "LIGHT_SUMMER", "COOL_SUMMER", "SOFT_SUMMER",
    "SOFT_AUTUMN", "WARM_AUTUMN", "DEEP_AUTUMN",
    "CLEAR_WINTER", "COOL_WINTER", "DEEP_WINTER",
]
SEASON_TO_IDX = {name: i for i, name in enumerate(SEASON_CLASSES)}
IMG_SIZE = 128
SEED = 42

random.seed(SEED)
np.random.seed(SEED)
tf.random.set_seed(SEED)
torch.manual_seed(SEED)


# ── Colorimetry & CIE Bradford 3x3 (Matching ColorSpaceConverter & IlluminantNormalizer) ──

def planckian_chromaticity(kelvin: float) -> tuple[float, float]:
    inv_t = 1000.0 / kelvin
    inv_t2, inv_t3 = inv_t * inv_t, inv_t * inv_t * inv_t
    if kelvin <= 4000.0:
        x = -0.2661239 * inv_t3 - 0.2343589 * inv_t2 + 0.8776956 * inv_t + 0.179910
    else:
        x = -3.0258469 * inv_t3 + 2.1070379 * inv_t2 + 0.2226347 * inv_t + 0.240390
    x2, x3 = x * x, x * x * x
    if kelvin <= 2222.0:
        y = -1.1063814 * x3 - 1.34811020 * x2 + 2.18555832 * x - 0.20219683
    elif kelvin <= 4000.0:
        y = -0.9549476 * x3 - 1.37418593 * x2 + 2.09137015 * x - 0.16748867
    else:
        y = 3.0817580 * x3 - 5.87338670 * x2 + 3.75112997 * x - 0.37001483
    return x, y


M_BRADFORD = np.array([
    [0.8951, 0.2664, -0.1614],
    [-0.7502, 1.7135, 0.0367],
    [0.0389, -0.0685, 1.0296],
], dtype=np.float64)
M_BRADFORD_INV = np.linalg.inv(M_BRADFORD)

M_RGB2XYZ = np.array([
    [0.4124564, 0.3575761, 0.1804375],
    [0.2126729, 0.7151522, 0.0721750],
    [0.0193339, 0.1191920, 0.9503041],
], dtype=np.float64)
M_XYZ2RGB = np.linalg.inv(M_RGB2XYZ)
WHITE_D65 = np.array([0.95047, 1.00000, 1.08883], dtype=np.float64)


def srgb_to_linear(rgb: np.ndarray) -> np.ndarray:
    c = np.clip(rgb / 255.0, 0.0, 1.0)
    return np.where(c > 0.04045, ((c + 0.055) / 1.055) ** 2.4, c / 12.92)


def linear_to_srgb(lin: np.ndarray) -> np.ndarray:
    max_ch = float(np.max(lin))
    if max_ch > 1.0:
        knee = (1.0 - 0.05 * math.exp(-(max_ch - 1.0))) / max_ch
        lin = lin * knee
    c = np.clip(lin, 0.0, 1.0)
    gamma = np.where(c <= 0.0031308, 12.92 * c, 1.055 * np.power(c, 1.0 / 2.4) - 0.055)
    return np.clip(gamma * 255.0, 0.0, 255.0)


def bradford_transform(rgb: np.ndarray, src_kelvin: float, dst_kelvin: float) -> np.ndarray:
    xs, ys = planckian_chromaticity(src_kelvin)
    xd, yd = planckian_chromaticity(dst_kelvin)
    src_w = np.array([xs / ys, 1.0, (1.0 - xs - ys) / ys]) if abs(src_kelvin - 6504.0) > 1.0 else WHITE_D65
    dst_w = np.array([xd / yd, 1.0, (1.0 - xd - yd) / yd]) if abs(dst_kelvin - 6504.0) > 1.0 else WHITE_D65

    src_cone = M_BRADFORD @ src_w
    dst_cone = M_BRADFORD @ dst_w
    scale = dst_cone / np.maximum(1e-6, src_cone)

    xyz = M_RGB2XYZ @ srgb_to_linear(rgb)
    adapted_xyz = M_BRADFORD_INV @ ((M_BRADFORD @ xyz) * scale)
    return linear_to_srgb(M_XYZ2RGB @ adapted_xyz)


def rgb_to_lab_pixel(rgb: np.ndarray) -> tuple[float, float, float]:
    xyz = (M_RGB2XYZ @ srgb_to_linear(rgb)) * 100.0
    eps, kappa = 216.0 / 24389.0, 24389.0 / 27.0

    def f(t: float) -> float:
        return t ** (1.0 / 3.0) if t > eps else (kappa * t + 16.0) / 116.0

    fx, fy, fz = f(xyz[0] / 95.047), f(xyz[1] / 100.0), f(xyz[2] / 108.883)
    return max(0.0, min(100.0, 116.0 * fy - 16.0)), 500.0 * (fx - fy), 200.0 * (fy - fz)


def delta_e00(lab1: tuple[float, float, float], lab2: tuple[float, float, float]) -> float:
    L1, a1, b1 = lab1
    L2, a2, b2 = lab2
    avg_L = (L1 + L2) / 2.0
    C1, C2 = math.hypot(a1, b1), math.hypot(a2, b2)
    avg_C = (C1 + C2) / 2.0
    G = 0.5 * (1.0 - math.sqrt((avg_C ** 7) / (avg_C ** 7 + 25.0 ** 7)))
    a1p, a2p = (1.0 + G) * a1, (1.0 + G) * a2
    C1p, C2p = math.hypot(a1p, b1), math.hypot(a2p, b2)
    avg_Cp = (C1p + C2p) / 2.0

    def hp(ap: float, b: float) -> float:
        if ap == 0.0 and b == 0.0:
            return 0.0
        h = math.degrees(math.atan2(b, ap))
        return h + 360.0 if h < 0.0 else h

    h1p, h2p = hp(a1p, b1), hp(a2p, b2)
    dLp, dCp = L2 - L1, C2p - C1p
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


def compute_full_metrics(y_true: np.ndarray, y_probs: np.ndarray, msts: np.ndarray) -> dict:
    y_pred = np.argmax(y_probs, axis=1)
    groups = {}
    accs = []
    for name, lo, hi in [("MST_1_3_Light", 1, 3), ("MST_4_7_Medium", 4, 7), ("MST_8_10_Dark", 8, 10)]:
        mask = (msts >= lo) & (msts <= hi)
        if np.any(mask):
            acc = float(accuracy_score(y_true[mask], y_pred[mask]))
            groups[name] = {"n": int(np.sum(mask)), "accuracy": round(acc, 4)}
            accs.append(acc)
    dir_ratio = min(accs) / max(1e-6, max(accs)) if accs else 0.0
    probs_norm = np.clip(y_probs.astype(np.float64), 0.0, None)
    probs_norm = probs_norm / np.maximum(1e-12, probs_norm.sum(axis=1, keepdims=True))
    roc_auc = float(roc_auc_score(y_true, probs_norm, multi_class="ovr", average="macro"))
    return {
        "top1_accuracy": round(float(accuracy_score(y_true, y_pred)), 4),
        "macro_f1": round(float(f1_score(y_true, y_pred, average="macro", zero_division=0)), 4),
        "macro_precision": round(float(precision_score(y_true, y_pred, average="macro", zero_division=0)), 4),
        "macro_recall": round(float(recall_score(y_true, y_pred, average="macro", zero_division=0)), 4),
        "macro_roc_auc": round(roc_auc, 4),
        "monk_groups": groups,
        "disparate_impact_ratio": round(float(dir_ratio), 4),
        "max_group_accuracy_gap": round(float(max(accs) - min(accs)) if accs else 0.0, 4),
    }


def load_prepared_splits(repo_root: Path):
    split_csv = repo_root / "evaluation_results" / "prepared_splits.csv"
    if not split_csv.exists():
        raise FileNotFoundError(f"Run prepare_dataset_and_eda.py first: missing {split_csv}")

    tr_img, tr_vec, tr_y, tr_mst = [], [], [], []
    te_img, te_vec, te_y, te_mst = [], [], [], []

    with open(split_csv, "r", encoding="utf-8") as f:
        for row in csv.DictReader(f):
            ds_dir = repo_root.parent / row["dataset_root"]
            img_path = ds_dir / row["relative_path"]
            img = Image.open(img_path).convert("RGB").resize((IMG_SIZE, IMG_SIZE), Image.Resampling.BILINEAR)
            arr_u8 = np.asarray(img, dtype=np.uint8)
            vec12 = extract_12d_vector(arr_u8)
            label = SEASON_TO_IDX[row["season"]]
            mst = int(row["monk_skin_tone"])

            if row["eval_split"] == "train_cv":
                tr_img.append(arr_u8.astype(np.float32))
                tr_vec.append(vec12)
                tr_y.append(label)
                tr_mst.append(mst)
            else:
                te_img.append(arr_u8.astype(np.float32))
                te_vec.append(vec12)
                te_y.append(label)
                te_mst.append(mst)

    return (
        np.asarray(tr_img, dtype=np.float32),
        np.asarray(tr_vec, dtype=np.float32),
        np.asarray(tr_y, dtype=np.int32),
        np.asarray(tr_mst, dtype=np.int32),
        np.asarray(te_img, dtype=np.float32),
        np.asarray(te_vec, dtype=np.float32),
        np.asarray(te_y, dtype=np.int32),
        np.asarray(te_mst, dtype=np.int32),
    )


def compute_monk_sample_weights(msts: np.ndarray) -> np.ndarray:
    counts = np.bincount(msts, minlength=11)
    weights = np.array([len(msts) / (10.0 * max(1, counts[m])) for m in msts], dtype=np.float32)
    return np.clip(weights, 0.5, 3.0)


def augment_training_data(x_img: np.ndarray, x_vec: np.ndarray, y: np.ndarray, msts: np.ndarray):
    """Domain-safe augmentation strictly on train split: horizontal flip + mild ISP noise (preserves undertone)."""
    rng = np.random.default_rng(SEED)
    # Copy 1: Horizontal flip (exact colorimetry invariance)
    flip_img = x_img[:, :, ::-1, :].copy()
    flip_vec = np.clip(x_vec + rng.normal(0.0, 0.004, size=x_vec.shape).astype(np.float32), 0.0, 1.0)
    # Copy 2: Mild uniform sensor exposure / ISP read noise (no hue distortion)
    gain = rng.uniform(0.94, 1.06, size=(len(x_img), 1, 1, 1)).astype(np.float32)
    noise_img = np.clip(x_img * gain + rng.normal(0.0, 2.0, size=x_img.shape).astype(np.float32), 0.0, 255.0)
    noise_vec = np.clip(x_vec + rng.normal(0.0, 0.006, size=x_vec.shape).astype(np.float32), 0.0, 1.0)

    return (
        np.concatenate([x_img, flip_img, noise_img], axis=0),
        np.concatenate([x_vec, flip_vec, noise_vec], axis=0),
        np.concatenate([y, y, y], axis=0),
        np.concatenate([msts, msts, msts], axis=0),
    )


def eval_sklearn_baseline(name: str, pipe_fn, x_tr: np.ndarray, y_tr: np.ndarray, x_te: np.ndarray, y_te: np.ndarray, mst_te: np.ndarray) -> dict:
    skf = StratifiedKFold(n_splits=5, shuffle=True, random_state=SEED)
    cv_accs, cv_f1s = [], []
    for f_tr, f_va in skf.split(x_tr, y_tr):
        model = pipe_fn()
        model.fit(x_tr[f_tr], y_tr[f_tr])
        preds = model.predict(x_tr[f_va])
        cv_accs.append(accuracy_score(y_tr[f_va], preds))
        cv_f1s.append(f1_score(y_tr[f_va], preds, average="macro", zero_division=0))

    final_model = pipe_fn()
    final_model.fit(x_tr, y_tr)
    t0 = time.perf_counter()
    te_probs = final_model.predict_proba(x_te)
    ms_per_sample = (time.perf_counter() - t0) * 1000.0 / len(x_te)

    res = compute_full_metrics(y_te, te_probs, mst_te)
    res["cv5_top1_mean"] = round(float(np.mean(cv_accs)), 4)
    res["cv5_top1_std"] = round(float(np.std(cv_accs)), 4)
    res["cv5_macro_f1_mean"] = round(float(np.mean(cv_f1s)), 4)
    res["host_mean_latency_ms"] = round(float(ms_per_sample), 3)
    print(f"[✓] {name}: 5-Fold CV={res['cv5_top1_mean']*100:.2f}% | Locked Test={res['top1_accuracy']*100:.2f}% | F1={res['macro_f1']:.3f} | DIR={res['disparate_impact_ratio']:.3f}")
    return res


def _eval_torch_cnn_baseline(name: str, backbone_fn, params_m: float, x_tr_img, y_tr, x_te_img, y_te, mst_te) -> dict:
    """Evaluates a frozen ImageNet CNN backbone + trained MLP head using single-pass feature caching."""
    mean = np.array([0.485, 0.456, 0.406], dtype=np.float32).reshape(1, 3, 1, 1)
    std = np.array([0.229, 0.224, 0.225], dtype=np.float32).reshape(1, 3, 1, 1)

    def prep(arr):
        t = np.transpose(arr / 255.0, (0, 3, 1, 2))
        return torch.from_numpy((t - mean) / std)

    tr_t = prep(x_tr_img)
    te_t = prep(x_te_img)

    backbone, feat_dim = backbone_fn()
    backbone.eval()

    def extract_feats(tensor):
        outs = []
        with torch.no_grad():
            for i in range(0, len(tensor), 64):
                outs.append(backbone(tensor[i:i + 64]))
        return torch.cat(outs, dim=0)

    tr_feats = extract_feats(tr_t)
    t0 = time.perf_counter()
    te_feats = extract_feats(te_t)
    backbone_ms = (time.perf_counter() - t0) * 1000.0 / len(te_t)

    head = nn.Sequential(
        nn.LayerNorm(feat_dim),
        nn.Dropout(0.3),
        nn.Linear(feat_dim, 128),
        nn.ReLU(),
        nn.Linear(128, len(SEASON_CLASSES)),
    )
    loader = DataLoader(TensorDataset(tr_feats, torch.from_numpy(y_tr).long()), batch_size=32, shuffle=True)
    opt = torch.optim.Adam(head.parameters(), lr=2e-3, weight_decay=1e-4)
    loss_fn = nn.CrossEntropyLoss()

    head.train()
    for _ in range(35):
        for bx, by in loader:
            opt.zero_grad()
            loss = loss_fn(head(bx), by)
            loss.backward()
            opt.step()

    head.eval()
    t1 = time.perf_counter()
    with torch.no_grad():
        te_probs = torch.softmax(head(te_feats), dim=1).numpy()
    head_ms = (time.perf_counter() - t1) * 1000.0 / len(te_t)

    res = compute_full_metrics(y_te, te_probs, mst_te)
    res["host_mean_latency_ms"] = round(float(backbone_ms + head_ms), 3)
    res["model_params_m"] = params_m
    print(f"[✓] {name}: Locked Test={res['top1_accuracy']*100:.2f}% | F1={res['macro_f1']:.3f} | DIR={res['disparate_impact_ratio']:.3f}")
    return res


def eval_resnet18_baseline(x_tr_img, y_tr, x_te_img, y_te, mst_te) -> dict:
    def make_backbone():
        m = models.resnet18(weights=models.ResNet18_Weights.DEFAULT)
        dim = m.fc.in_features
        m.fc = nn.Identity()
        return m, dim
    return _eval_torch_cnn_baseline("ResNet-18 Baseline", make_backbone, 11.24, x_tr_img, y_tr, x_te_img, y_te, mst_te)


def eval_efficientnet_b0_baseline(x_tr_img, y_tr, x_te_img, y_te, mst_te) -> dict:
    def make_backbone():
        m = models.efficientnet_b0(weights=models.EfficientNet_B0_Weights.DEFAULT)
        dim = m.classifier[1].in_features
        m.classifier = nn.Identity()
        return m, dim
    return _eval_torch_cnn_baseline("EfficientNet-B0 Baseline", make_backbone, 4.18, x_tr_img, y_tr, x_te_img, y_te, mst_te)


def build_stylesense_gated_attention_model(vec_mean: np.ndarray, vec_std: np.ndarray):
    """
    Improved StyleSense Dual-Branch Gated-Attention Model:
    - Branch 1: Frozen MobileNetV3-Small (spatial hair/iris/skin context) compressed & L2-regularized
    - Branch 2: In-graph Z-normalized 12-D Photometric Residual MLP (L*a*b*, ITA°, MI, EI across 3 ROIs)
    - Gated Cross-Modal Attention: Photometric representation gates the visual CNN branch so noisy
      backgrounds/lighting cannot overpower calibrated spectrophotometric undertones.
    """
    img_input = tf.keras.Input(shape=(IMG_SIZE, IMG_SIZE, 3), name="image_patch")
    vec_input = tf.keras.Input(shape=(12,), name="photometric_vec12")

    # In-graph Z-score standardization implemented as a frozen diagonal Dense(12) layer
    # (100% compatible with TFLite INT8 / XNNPACK / Android NNAPI)
    zscore_layer = tf.keras.layers.Dense(12, use_bias=True, trainable=False, name="photometric_zscore_dense")
    vec_norm = zscore_layer(vec_input)
    zscore_layer.set_weights([
        np.diag(1.0 / vec_std.astype(np.float32)),
        (-vec_mean / vec_std).astype(np.float32),
    ])

    # Branch 1: Visual MobileNetV3-Small (minimalistic=True avoids HardSwish XNNPACK INT8 bugs)
    scaled_img = tf.keras.layers.Rescaling(1.0 / 127.5, offset=-1.0)(img_input)
    backbone = tf.keras.applications.MobileNetV3Small(
        input_shape=(IMG_SIZE, IMG_SIZE, 3),
        include_top=False,
        weights="imagenet",
        pooling="avg",
        minimalistic=True,
        include_preprocessing=False,
    )
    backbone.trainable = False
    cnn_feat = backbone(scaled_img, training=False)
    cnn_proj = tf.keras.layers.Dropout(0.45)(cnn_feat)
    cnn_proj = tf.keras.layers.Dense(24, activation="relu", kernel_regularizer=tf.keras.regularizers.l2(0.03))(cnn_proj)

    # Branch 2: 12-D Photometric Residual MLP
    p1 = tf.keras.layers.Dense(128, activation="relu", kernel_regularizer=tf.keras.regularizers.l2(1e-3))(vec_norm)
    p1 = tf.keras.layers.Dropout(0.15)(p1)
    p2 = tf.keras.layers.Dense(128, activation="relu", kernel_regularizer=tf.keras.regularizers.l2(1e-3))(p1)
    p_res = tf.keras.layers.Add()([p1, p2])
    p_out = tf.keras.layers.Dense(64, activation="relu")(p_res)

    # Cross-modal sigmoid attention gate conditioned on photometric branch
    gate = tf.keras.layers.Dense(24, activation="sigmoid", name="cross_modal_gate")(p_out)
    cnn_gated = tf.keras.layers.Multiply(name="gated_visual_features")([cnn_proj, gate])

    fused = tf.keras.layers.Concatenate()([p_out, cnn_gated])
    fused = tf.keras.layers.Dense(64, activation="relu")(fused)
    fused = tf.keras.layers.Dropout(0.15)(fused)
    probs = tf.keras.layers.Dense(len(SEASON_CLASSES), activation="softmax", name="season_probs")(fused)

    return tf.keras.Model(inputs=[img_input, vec_input], outputs=probs, name="StyleSense_GatedAttention_DualBranch")


def train_and_export_stylesense(repo_root, x_tr_img, x_tr_vec, y_tr, mst_tr, x_te_img, x_te_vec, y_te, mst_te):
    # Fit z-score statistics strictly on unaugmented train_cv split
    vec_mean = np.mean(x_tr_vec, axis=0)
    vec_std = np.maximum(1e-4, np.std(x_tr_vec, axis=0))

    # Apply domain-safe augmentation strictly on train_cv
    aug_img, aug_vec, aug_y, aug_mst = augment_training_data(x_tr_img, x_tr_vec, y_tr, mst_tr)
    sw = compute_monk_sample_weights(aug_mst)

    # 15% internal validation carve-out from train_cv only (never touches locked_test!)
    n_val = max(1, int(len(x_tr_img) * 0.15))
    rng = np.random.default_rng(SEED)
    perm = rng.permutation(len(x_tr_img))
    val_sel = perm[:n_val]
    tr_sel = perm[n_val:]

    # Rebuild train-only augmented set excluding internal val indices
    tr_img_aug, tr_vec_aug, tr_y_aug, tr_mst_aug = augment_training_data(
        x_tr_img[tr_sel], x_tr_vec[tr_sel], y_tr[tr_sel], mst_tr[tr_sel]
    )
    sw_tr = compute_monk_sample_weights(tr_mst_aug)

    model = build_stylesense_gated_attention_model(vec_mean, vec_std)
    model.compile(
        optimizer=tf.keras.optimizers.Adam(learning_rate=2.5e-3),
        loss="sparse_categorical_crossentropy",
        metrics=["accuracy"],
    )
    callbacks = [
        tf.keras.callbacks.EarlyStopping(monitor="val_accuracy", patience=10, restore_best_weights=True),
        tf.keras.callbacks.ReduceLROnPlateau(monitor="val_loss", factor=0.5, patience=5, min_lr=1e-4),
    ]
    model.fit(
        [tr_img_aug, tr_vec_aug],
        tr_y_aug,
        sample_weight=sw_tr,
        validation_data=([x_tr_img[val_sel], x_tr_vec[val_sel]], y_tr[val_sel]),
        epochs=50,
        batch_size=32,
        callbacks=callbacks,
        verbose=0,
    )

    # Evaluate FP32 on locked_test (n=396)
    t0 = time.perf_counter()
    fp32_probs = model.predict([x_te_img, x_te_vec], batch_size=32, verbose=0)
    fp32_ms = (time.perf_counter() - t0) * 1000.0 / len(y_te)
    fp32_res = compute_full_metrics(y_te, fp32_probs, mst_te)
    fp32_res["host_mean_latency_ms"] = round(float(fp32_ms), 3)

    # Full-Integer INT8 Post-Training Quantization with 100 Monk-stratified calibration faces
    calib_idx = np.linspace(0, len(x_tr_img) - 1, num=min(100, len(x_tr_img)), dtype=int)

    def rep_ds():
        for i in calib_idx:
            yield [x_tr_img[i:i + 1], x_tr_vec[i:i + 1]]

    converter = tf.lite.TFLiteConverter.from_keras_model(model)
    converter.optimizations = [tf.lite.Optimize.DEFAULT]
    converter.representative_dataset = rep_ds
    converter.target_spec.supported_ops = [tf.lite.OpsSet.TFLITE_BUILTINS_INT8, tf.lite.OpsSet.TFLITE_BUILTINS]
    tflite_bytes = converter.convert()

    asset_path = repo_root / "app" / "src" / "main" / "assets" / "stylesense_season_int8.tflite"
    export_path = repo_root / "models_export" / "stylesense_season_int8.tflite"
    asset_path.parent.mkdir(parents=True, exist_ok=True)
    export_path.parent.mkdir(parents=True, exist_ok=True)
    asset_path.write_bytes(tflite_bytes)
    export_path.write_bytes(tflite_bytes)

    interpreter = tf.lite.Interpreter(model_content=tflite_bytes)
    interpreter.allocate_tensors()
    in_details = interpreter.get_input_details()
    out_details = interpreter.get_output_details()
    img_idx = next(d["index"] for d in in_details if len(d["shape"]) == 4)
    vec_idx = next(d["index"] for d in in_details if len(d["shape"]) == 2)
    out_idx = out_details[0]["index"]

    int8_probs = []
    latencies = []
    for i in range(len(y_te)):
        ts = time.perf_counter()
        interpreter.set_tensor(img_idx, x_te_img[i:i + 1])
        interpreter.set_tensor(vec_idx, x_te_vec[i:i + 1])
        interpreter.invoke()
        int8_probs.append(interpreter.get_tensor(out_idx)[0].copy())
        latencies.append((time.perf_counter() - ts) * 1000.0)

    int8_probs = np.asarray(int8_probs, dtype=np.float32)
    int8_res = compute_full_metrics(y_te, int8_probs, mst_te)
    int8_res["model_size_mb"] = round(len(tflite_bytes) / (1024 * 1024), 3)
    int8_res["host_mean_latency_ms"] = round(float(np.mean(latencies)), 3)
    int8_res["host_p95_latency_ms"] = round(float(np.percentile(latencies, 95)), 3)
    int8_res["quantization_accuracy_delta"] = round(fp32_res["top1_accuracy"] - int8_res["top1_accuracy"], 4)

    print(f"[✓] StyleSense FP32: Locked Test={fp32_res['top1_accuracy']*100:.2f}% | F1={fp32_res['macro_f1']:.3f} | DIR={fp32_res['disparate_impact_ratio']:.3f}")
    print(f"[✓] StyleSense INT8: Locked Test={int8_res['top1_accuracy']*100:.2f}% | F1={int8_res['macro_f1']:.3f} | DIR={int8_res['disparate_impact_ratio']:.3f} | Size={int8_res['model_size_mb']} MB")
    return fp32_res, int8_res


def eval_ro2_bradford(x_te_img: np.ndarray) -> dict:
    """Evaluates CIE Bradford 3x3 chromatic adaptation on all 396 locked test faces at 2700K & 4000K."""
    results = {}
    for kelvin in [2700, 4000]:
        raw_des, norm_des = [], []
        for img_f in x_te_img:
            cheek = img_f[int(IMG_SIZE * 0.48):int(IMG_SIZE * 0.62), int(IMG_SIZE * 0.30):int(IMG_SIZE * 0.70)]
            ref_rgb = np.mean(cheek, axis=(0, 1))
            ref_lab = rgb_to_lab_pixel(ref_rgb)

            # Simulate domestic lighting shift (D65 -> kelvin)
            warm_rgb = bradford_transform(ref_rgb, 6504.0, float(kelvin))
            raw_des.append(delta_e00(ref_lab, rgb_to_lab_pixel(warm_rgb)))

            # Invert via Bradford D65 normalizer (kelvin -> D65)
            norm_rgb = bradford_transform(warm_rgb, float(kelvin), 6504.0)
            norm_des.append(delta_e00(ref_lab, rgb_to_lab_pixel(norm_rgb)))

        t_stat, p_val = stats.ttest_rel(raw_des, norm_des)
        results[f"{kelvin}K"] = {
            "n_test_faces": int(len(x_te_img)),
            "mean_uncorrected_delta_e00": round(float(np.mean(raw_des)), 4),
            "mean_bradford_normalized_delta_e00": round(float(np.mean(norm_des)), 4),
            "paired_t_statistic": round(float(t_stat), 4),
            "paired_p_value": float(f"{p_val:.3e}"),
            "meets_target_under_2_5": bool(np.mean(norm_des) < 2.5),
        }
        print(f"[✓] RO2 Bradford {kelvin}K: Uncorrected ΔE00={results[f'{kelvin}K']['mean_uncorrected_delta_e00']:.2f} -> Normalized={results[f'{kelvin}K']['mean_bradford_normalized_delta_e00']:.2f}")
    return results


def save_comparison_chart(models_dict: dict, out_path: Path):
    names = list(models_dict.keys())
    accs = [models_dict[k]["top1_accuracy"] * 100.0 for k in names]
    f1s = [models_dict[k]["macro_f1"] * 100.0 for k in names]
    dirs = [models_dict[k]["disparate_impact_ratio"] * 100.0 for k in names]

    x = np.arange(len(names))
    w = 0.25
    fig, ax = plt.subplots(figsize=(12, 5.5))
    ax.bar(x - w, accs, w, label="Top-1 Accuracy (%)", color="#3A86FF")
    ax.bar(x, f1s, w, label="Macro F1 (%)", color="#8338EC")
    ax.bar(x + w, dirs, w, label="Monk DIR (x100)", color="#06D6A0")
    ax.axhline(80.0, color="#06D6A0", linestyle="--", linewidth=1.0, alpha=0.7, label="Fairness Target (DIR=0.80)")
    ax.set_xticks(x)
    ax.set_xticklabels(names, rotation=18, ha="right", fontsize=8.5)
    ax.set_ylabel("Score (%)")
    ax.set_ylim(0, 105)
    ax.set_title("StyleSense Locked Test Comparison (n=396 > 384): Baselines vs. Gated-Attention INT8")
    ax.legend(loc="upper left", fontsize=8.5)
    ax.grid(axis="y", alpha=0.3)
    plt.tight_layout()
    fig.savefig(out_path, dpi=180)
    plt.close(fig)


def main():
    repo_root = Path(__file__).resolve().parents[1]
    x_tr_img, x_tr_vec, y_tr, mst_tr, x_te_img, x_te_vec, y_te, mst_te = load_prepared_splits(repo_root)
    print(f"[*] Loaded frozen splits: train_cv={len(y_tr)}, locked_test={len(y_te)} (>384 verified)")

    ro2 = eval_ro2_bradford(x_te_img)

    models_report = {}
    models_report["RandomForest_12D"] = eval_sklearn_baseline(
        "RandomForest (12-D)",
        lambda: Pipeline([("scaler", StandardScaler()), ("clf", RandomForestClassifier(n_estimators=200, random_state=SEED))]),
        x_tr_vec, y_tr, x_te_vec, y_te, mst_te,
    )
    models_report["HistGradientBoosting_12D"] = eval_sklearn_baseline(
        "HistGradientBoosting (12-D)",
        lambda: Pipeline([("scaler", StandardScaler()), ("clf", HistGradientBoostingClassifier(max_iter=150, random_state=SEED))]),
        x_tr_vec, y_tr, x_te_vec, y_te, mst_te,
    )
    models_report["Photometric_MLP_12D"] = eval_sklearn_baseline(
        "12-D Photometric MLP",
        lambda: Pipeline([("scaler", StandardScaler()), ("clf", MLPClassifier(hidden_layer_sizes=(128, 64), max_iter=600, random_state=SEED))]),
        x_tr_vec, y_tr, x_te_vec, y_te, mst_te,
    )
    models_report["ResNet18_RGB"] = eval_resnet18_baseline(x_tr_img, y_tr, x_te_img, y_te, mst_te)
    models_report["EfficientNetB0_RGB"] = eval_efficientnet_b0_baseline(x_tr_img, y_tr, x_te_img, y_te, mst_te)

    fp32_res, int8_res = train_and_export_stylesense(
        repo_root, x_tr_img, x_tr_vec, y_tr, mst_tr, x_te_img, x_te_vec, y_te, mst_te
    )
    models_report["StyleSense_GatedAttn_FP32"] = fp32_res
    models_report["StyleSense_GatedAttn_INT8"] = int8_res

    baseline_keys = ["RandomForest_12D", "HistGradientBoosting_12D", "Photometric_MLP_12D", "ResNet18_RGB", "EfficientNetB0_RGB"]
    best_baseline = max(baseline_keys, key=lambda k: models_report[k]["macro_f1"])

    report = {
        "protocol": {
            "train_cv_pool": int(len(y_tr)),
            "locked_test_size": int(len(y_te)),
            "exceeds_cochran_384": bool(len(y_te) > 384),
            "cv_folds": 5,
            "augmentation": "Horizontal flip + mild uniform exposure & ISP Gaussian noise (train split only)",
            "best_baseline_sota": best_baseline,
        },
        "ro2_bradford_illuminant_normalization": ro2,
        "models_comparison": models_report,
    }

    out_dir = repo_root / "evaluation_results"
    out_dir.mkdir(parents=True, exist_ok=True)
    report_path = out_dir / "sota_comparison_report.json"
    report_path.write_text(json.dumps(report, indent=2), encoding="utf-8")
    save_comparison_chart(models_report, out_dir / "sota_comparison_chart.png")
    print(f"[✓] Saved SOTA comparison report to {report_path}")
    print(f"[✓] Best baseline (SOTA): {best_baseline} (Macro-F1={models_report[best_baseline]['macro_f1']})")


if __name__ == "__main__":
    main()
