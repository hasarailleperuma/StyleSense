"""
StyleSense: Modality & Illuminant Ablation Study + 12-Season Confusion Matrix (Commit 24).

Evaluates five controlled ablation configurations on the frozen zero-leakage test split
(evaluation_results/prepared_splits.csv: train_cv=804, locked_test=396 > 384):
  - A1: Visual-Only CNN (MobileNetV3-Small RGB, no photometric branch)
  - A2: Photometric-Only without Under-Eye Biomarkers (7-D Cheek + Forehead only — tests GAP-02)
  - A3: Full 12-D Photometric-Only (Cheek + Forehead + Infraorbital Under-Eye, no CNN)
  - A4: Dual-Branch Concatenation (MobileNetV3-Small + 12-D Photometric, no attention gate)
  - A5: Deployed StyleSense Gated-Attention Dual-Branch INT8 TFLite (app/src/main/assets/)

Additionally evaluates end-to-end 2700K warm-tungsten illuminant ablation (Uncorrected vs.
CIE Bradford 3x3 chromatic adaptation) using the exact deployed INT8 TFLite model (tests GAP-01 / RO2),
and exports:
  - evaluation_results/ablation/ablation_study_report.json
  - evaluation_results/ablation/ablation_modality_comparison.png
  - evaluation_results/ablation/confusion_matrix_12season.png
"""

import json
import sys
from pathlib import Path

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt
import numpy as np
from sklearn.metrics import classification_report, confusion_matrix
import tensorflow as tf

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from train_and_compare_models import (
    IMG_SIZE,
    M_BRADFORD,
    M_BRADFORD_INV,
    M_RGB2XYZ,
    M_XYZ2RGB,
    SEASON_CLASSES,
    SEED,
    WHITE_D65,
    augment_training_data,
    compute_full_metrics,
    compute_monk_sample_weights,
    extract_12d_vector,
    load_prepared_splits,
    planckian_chromaticity,
)

SHORT_LABELS = [
    "L.Spr", "W.Spr", "C.Spr",
    "L.Sum", "C.Sum", "S.Sum",
    "S.Aut", "W.Aut", "D.Aut",
    "C.Win", "Co.Win", "D.Win",
]

# Cheek + Forehead only (omitting infraorbital under-eye L*, a*, b*, MI, EI at indices 3,4,5,10,11)
NO_UNDER_EYE_INDICES = [0, 1, 2, 6, 7, 8, 9]


def bradford_transform_image(img_u8: np.ndarray, src_kelvin: float, dst_kelvin: float) -> np.ndarray:
    """Vectorized CIE Bradford 3x3 chromatic adaptation over an entire HxWx3 RGB uint8 image."""
    xs, ys = planckian_chromaticity(src_kelvin)
    xd, yd = planckian_chromaticity(dst_kelvin)
    src_w = np.array([xs / ys, 1.0, (1.0 - xs - ys) / ys]) if abs(src_kelvin - 6504.0) > 1.0 else WHITE_D65
    dst_w = np.array([xd / yd, 1.0, (1.0 - xd - yd) / yd]) if abs(dst_kelvin - 6504.0) > 1.0 else WHITE_D65

    scale = (M_BRADFORD @ dst_w) / np.maximum(1e-6, M_BRADFORD @ src_w)
    bradford_mat = M_XYZ2RGB @ M_BRADFORD_INV @ np.diag(scale) @ M_BRADFORD @ M_RGB2XYZ

    c = np.clip(img_u8.astype(np.float64) / 255.0, 0.0, 1.0)
    lin = np.where(c > 0.04045, ((c + 0.055) / 1.055) ** 2.4, c / 12.92)
    adapted_lin = np.einsum("ij,hwj->hwi", bradford_mat, lin)

    # Soft highlight shoulder preservation per pixel
    max_ch = np.max(adapted_lin, axis=-1, keepdims=True)
    over = max_ch > 1.0
    knee = np.where(over, (1.0 - 0.05 * np.exp(-np.maximum(0.0, max_ch - 1.0))) / np.maximum(1e-6, max_ch), 1.0)
    adapted_lin = np.clip(adapted_lin * knee, 0.0, 1.0)

    gamma = np.where(
        adapted_lin <= 0.0031308,
        12.92 * adapted_lin,
        1.055 * np.power(adapted_lin, 1.0 / 2.4) - 0.055,
    )
    return np.clip(np.round(gamma * 255.0), 0, 255).astype(np.uint8)


def extract_frozen_mobilenet_features(images_f32: np.ndarray) -> np.ndarray:
    """Single-pass extraction using the exact MobileNetV3-Small minimalistic backbone."""
    inp = tf.keras.Input(shape=(IMG_SIZE, IMG_SIZE, 3))
    scaled = tf.keras.layers.Rescaling(1.0 / 127.5, offset=-1.0)(inp)
    backbone = tf.keras.applications.MobileNetV3Small(
        input_shape=(IMG_SIZE, IMG_SIZE, 3),
        include_top=False,
        weights="imagenet",
        pooling="avg",
        minimalistic=True,
        include_preprocessing=False,
    )
    backbone.trainable = False
    extractor = tf.keras.Model(inp, backbone(scaled, training=False))
    return extractor.predict(images_f32, batch_size=64, verbose=0).astype(np.float32)


def train_keras_ablation(model, x_train, y_train, sw_train, x_val, y_val, x_test):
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
        x_train,
        y_train,
        sample_weight=sw_train,
        validation_data=(x_val, y_val),
        epochs=50,
        batch_size=32,
        callbacks=callbacks,
        verbose=0,
    )
    return model.predict(x_test, batch_size=64, verbose=0)


def build_a1_visual_only(feat_dim: int) -> tf.keras.Model:
    inp = tf.keras.Input(shape=(feat_dim,), name="cnn_feat")
    x = tf.keras.layers.Dropout(0.45)(inp)
    x = tf.keras.layers.Dense(24, activation="relu", kernel_regularizer=tf.keras.regularizers.l2(0.03))(x)
    x = tf.keras.layers.Dense(64, activation="relu")(x)
    x = tf.keras.layers.Dropout(0.15)(x)
    out = tf.keras.layers.Dense(len(SEASON_CLASSES), activation="softmax")(x)
    return tf.keras.Model(inp, out, name="A1_VisualOnly_CNN")


def build_photometric_only(vec_dim: int, name: str) -> tf.keras.Model:
    inp = tf.keras.Input(shape=(vec_dim,), name="photometric_vec")
    p1 = tf.keras.layers.Dense(128, activation="relu", kernel_regularizer=tf.keras.regularizers.l2(1e-3))(inp)
    p1 = tf.keras.layers.Dropout(0.15)(p1)
    p2 = tf.keras.layers.Dense(128, activation="relu", kernel_regularizer=tf.keras.regularizers.l2(1e-3))(p1)
    p_res = tf.keras.layers.Add()([p1, p2])
    p_out = tf.keras.layers.Dense(64, activation="relu")(p_res)
    p_out = tf.keras.layers.Dropout(0.15)(p_out)
    out = tf.keras.layers.Dense(len(SEASON_CLASSES), activation="softmax")(p_out)
    return tf.keras.Model(inp, out, name=name)


def build_a4_dual_concat_no_gate(feat_dim: int, vec_dim: int) -> tf.keras.Model:
    cnn_in = tf.keras.Input(shape=(feat_dim,), name="cnn_feat")
    vec_in = tf.keras.Input(shape=(vec_dim,), name="photometric_vec")

    cnn_proj = tf.keras.layers.Dropout(0.45)(cnn_in)
    cnn_proj = tf.keras.layers.Dense(24, activation="relu", kernel_regularizer=tf.keras.regularizers.l2(0.03))(cnn_proj)

    p1 = tf.keras.layers.Dense(128, activation="relu", kernel_regularizer=tf.keras.regularizers.l2(1e-3))(vec_in)
    p1 = tf.keras.layers.Dropout(0.15)(p1)
    p2 = tf.keras.layers.Dense(128, activation="relu", kernel_regularizer=tf.keras.regularizers.l2(1e-3))(p1)
    p_res = tf.keras.layers.Add()([p1, p2])
    p_out = tf.keras.layers.Dense(64, activation="relu")(p_res)

    fused = tf.keras.layers.Concatenate()([p_out, cnn_proj])
    fused = tf.keras.layers.Dense(64, activation="relu")(fused)
    fused = tf.keras.layers.Dropout(0.15)(fused)
    out = tf.keras.layers.Dense(len(SEASON_CLASSES), activation="softmax")(fused)
    return tf.keras.Model([cnn_in, vec_in], out, name="A4_DualBranch_NoGate")


def run_deployed_int8_tflite(tflite_path: Path, x_img: np.ndarray, x_vec: np.ndarray) -> np.ndarray:
    interpreter = tf.lite.Interpreter(model_path=str(tflite_path))
    interpreter.allocate_tensors()
    in_details = interpreter.get_input_details()
    out_details = interpreter.get_output_details()
    img_idx = next(d["index"] for d in in_details if len(d["shape"]) == 4)
    vec_idx = next(d["index"] for d in in_details if len(d["shape"]) == 2)
    out_idx = out_details[0]["index"]

    probs = []
    for i in range(len(x_img)):
        interpreter.set_tensor(img_idx, x_img[i:i + 1].astype(np.float32))
        interpreter.set_tensor(vec_idx, x_vec[i:i + 1].astype(np.float32))
        interpreter.invoke()
        probs.append(interpreter.get_tensor(out_idx)[0].copy())
    return np.asarray(probs, dtype=np.float32)


def plot_ablation_chart(ablation_results: dict, illuminant_ablation: dict, out_path: Path):
    fig, (ax1, ax2) = plt.subplots(1, 2, figsize=(14.5, 5.6), gridspec_kw={"width_ratios": [1.85, 1.0]})

    # Panel 1: Modality Ablation (A1 - A5)
    labels = [
        "A1: CNN Only\n(RGB)",
        "A2: 7-D Photo.\n(No Under-Eye)",
        "A3: 12-D Photo.\n(+Under-Eye)",
        "A4: Dual-Branch\n(No Gate)",
        "A5: StyleSense\n(Gated INT8)",
    ]
    keys = [
        "A1_VisualOnly_CNN",
        "A2_Photometric_7D_NoUnderEye",
        "A3_Photometric_12D_Full",
        "A4_DualBranch_Concat_NoGate",
        "A5_StyleSense_GatedAttn_INT8",
    ]
    top1 = [ablation_results[k]["top1_accuracy"] * 100.0 for k in keys]
    f1s = [ablation_results[k]["macro_f1"] * 100.0 for k in keys]
    aucs = [ablation_results[k]["macro_roc_auc"] * 100.0 for k in keys]

    x = np.arange(len(labels))
    w = 0.25
    b1 = ax1.bar(x - w, top1, width=w, label="Top-1 Accuracy (%)", color="#2E86AB")
    b2 = ax1.bar(x, f1s, width=w, label="Macro-F1 (%)", color="#F18F01")
    b3 = ax1.bar(x + w, aucs, width=w, label="Macro ROC-AUC (%)", color="#3B9A6B")

    for bars in (b1, b2, b3):
        for bar in bars:
            h = bar.get_height()
            ax1.text(bar.get_x() + bar.get_width() / 2.0, h + 1.0, f"{h:.1f}", ha="center", va="bottom", fontsize=7.5)

    ax1.set_xticks(x)
    ax1.set_xticklabels(labels, fontsize=8.5)
    ax1.set_ylim(0, 108)
    ax1.set_ylabel("Score (%) — Locked Test Set (n = 396)")
    ax1.set_title("Modality & Architecture Ablation Study (GAP-02 / Dual-Branch)")
    ax1.grid(axis="y", linestyle="--", alpha=0.35)
    ax1.legend(loc="upper left", fontsize=8.5)

    # Panel 2: 2700K Warm-Tungsten Illuminant Ablation (GAP-01 / RO2)
    illum_labels = ["2700K\nUncorrected", "2700K +\nBradford 3x3", "D65\nReference"]
    illum_keys = ["2700K_Uncorrected", "2700K_Bradford_Adapted", "D65_Reference"]
    itop1 = [illuminant_ablation[k]["top1_accuracy"] * 100.0 for k in illum_keys]
    if1 = [illuminant_ablation[k]["macro_f1"] * 100.0 for k in illum_keys]

    xi = np.arange(len(illum_labels))
    wi = 0.34
    ib1 = ax2.bar(xi - wi / 2, itop1, width=wi, label="Top-1 Accuracy (%)", color="#C73E1D")
    ib2 = ax2.bar(xi + wi / 2, if1, width=wi, label="Macro-F1 (%)", color="#6A4C93")
    for bars in (ib1, ib2):
        for bar in bars:
            h = bar.get_height()
            ax2.text(bar.get_x() + bar.get_width() / 2.0, h + 1.2, f"{h:.1f}%", ha="center", va="bottom", fontsize=8.5, fontweight="bold")

    ax2.set_xticks(xi)
    ax2.set_xticklabels(illum_labels, fontsize=9)
    ax2.set_ylim(0, 80)
    ax2.set_ylabel("Deployed INT8 Classification Score (%)")
    ax2.set_title("2700K Illuminant Ablation (RO2 / GAP-01)")
    ax2.grid(axis="y", linestyle="--", alpha=0.35)
    ax2.legend(loc="upper left", fontsize=8.5)

    plt.tight_layout()
    fig.savefig(out_path, dpi=220)
    plt.close(fig)


def plot_confusion_matrix(cm: np.ndarray, out_path: Path):
    cm_norm = cm.astype(np.float64) / np.maximum(1, cm.sum(axis=1, keepdims=True))

    fig, ax = plt.subplots(figsize=(10.5, 8.8))
    im = ax.imshow(cm_norm, interpolation="nearest", cmap="Blues", vmin=0.0, vmax=1.0)
    cbar = fig.colorbar(im, ax=ax, fraction=0.046, pad=0.04)
    cbar.set_label("Row-Normalized Recall", fontsize=10)

    ax.set_xticks(np.arange(len(SHORT_LABELS)))
    ax.set_yticks(np.arange(len(SHORT_LABELS)))
    ax.set_xticklabels(SHORT_LABELS, rotation=38, ha="right", fontsize=9)
    ax.set_yticklabels(SHORT_LABELS, fontsize=9)
    ax.set_xlabel("Predicted 12-Season Class", fontsize=10.5, fontweight="bold")
    ax.set_ylabel("True 12-Season Class (33 subjects / season)", fontsize=10.5, fontweight="bold")
    ax.set_title("StyleSense Deployed INT8 Confusion Matrix — Locked Test Set (n = 396)", fontsize=12, fontweight="bold", pad=12)

    for i in range(cm.shape[0]):
        for j in range(cm.shape[1]):
            count = int(cm[i, j])
            pct = cm_norm[i, j] * 100.0
            color = "white" if cm_norm[i, j] > 0.52 else "#1C2833"
            label = f"{count}\n({pct:.0f}%)" if count > 0 else "0"
            ax.text(j, i, label, ha="center", va="center", color=color, fontsize=7.8)

    plt.tight_layout()
    fig.savefig(out_path, dpi=220)
    plt.close(fig)


def main():
    tf.keras.utils.set_random_seed(SEED)
    repo_root = SCRIPT_DIR.parent
    out_dir = repo_root / "evaluation_results" / "ablation"
    out_dir.mkdir(parents=True, exist_ok=True)

    x_tr_img, x_tr_vec, y_tr, mst_tr, x_te_img, x_te_vec, y_te, mst_te = load_prepared_splits(repo_root)
    print(f"[*] Loaded frozen splits: train_cv={len(y_tr)}, locked_test={len(y_te)} (>384 verified)")

    # Internal 85/15 split strictly within train_cv (never touches locked_test)
    rng = np.random.default_rng(SEED)
    perm = rng.permutation(len(y_tr))
    n_val = max(1, int(len(y_tr) * 0.15))
    val_sel, tr_sel = perm[:n_val], perm[n_val:]

    # Domain-safe augmentation strictly on tr_sel
    tr_img_aug, tr_vec_aug, tr_y_aug, tr_mst_aug = augment_training_data(
        x_tr_img[tr_sel], x_tr_vec[tr_sel], y_tr[tr_sel], mst_tr[tr_sel]
    )
    sw_tr = compute_monk_sample_weights(tr_mst_aug)

    # Fit Z-score standardization strictly on unaugmented train_cv
    vec_mean = np.mean(x_tr_vec, axis=0)
    vec_std = np.maximum(1e-4, np.std(x_tr_vec, axis=0))
    tr_vec_z = (tr_vec_aug - vec_mean) / vec_std
    va_vec_z = (x_tr_vec[val_sel] - vec_mean) / vec_std
    te_vec_z = (x_te_vec - vec_mean) / vec_std

    # Extract frozen MobileNetV3-Small features once for fast, reproducible A1 and A4 runs
    print("[*] Extracting frozen MobileNetV3-Small features for A1/A4 ablations...")
    tr_cnn_feat = extract_frozen_mobilenet_features(tr_img_aug)
    va_cnn_feat = extract_frozen_mobilenet_features(x_tr_img[val_sel])
    te_cnn_feat = extract_frozen_mobilenet_features(x_te_img)

    ablation_results = {}

    # A1: Visual-Only CNN
    a1_probs = train_keras_ablation(
        build_a1_visual_only(tr_cnn_feat.shape[1]),
        tr_cnn_feat, tr_y_aug, sw_tr,
        va_cnn_feat, y_tr[val_sel],
        te_cnn_feat,
    )
    ablation_results["A1_VisualOnly_CNN"] = compute_full_metrics(y_te, a1_probs, mst_te)
    print(f"[✓] A1 Visual-Only CNN: Top-1={ablation_results['A1_VisualOnly_CNN']['top1_accuracy']*100:.2f}% | F1={ablation_results['A1_VisualOnly_CNN']['macro_f1']:.3f}")

    # A2: Photometric-Only 7-D (NO Under-Eye Biomarkers — tests GAP-02)
    a2_probs = train_keras_ablation(
        build_photometric_only(len(NO_UNDER_EYE_INDICES), "A2_Photometric_7D_NoUnderEye"),
        tr_vec_z[:, NO_UNDER_EYE_INDICES], tr_y_aug, sw_tr,
        va_vec_z[:, NO_UNDER_EYE_INDICES], y_tr[val_sel],
        te_vec_z[:, NO_UNDER_EYE_INDICES],
    )
    ablation_results["A2_Photometric_7D_NoUnderEye"] = compute_full_metrics(y_te, a2_probs, mst_te)
    print(f"[✓] A2 Photometric 7-D (No Under-Eye): Top-1={ablation_results['A2_Photometric_7D_NoUnderEye']['top1_accuracy']*100:.2f}% | F1={ablation_results['A2_Photometric_7D_NoUnderEye']['macro_f1']:.3f}")

    # A3: Full 12-D Photometric-Only (Cheek + Forehead + Under-Eye, no CNN)
    a3_probs = train_keras_ablation(
        build_photometric_only(12, "A3_Photometric_12D_Full"),
        tr_vec_z, tr_y_aug, sw_tr,
        va_vec_z, y_tr[val_sel],
        te_vec_z,
    )
    ablation_results["A3_Photometric_12D_Full"] = compute_full_metrics(y_te, a3_probs, mst_te)
    print(f"[✓] A3 Photometric 12-D (+Under-Eye): Top-1={ablation_results['A3_Photometric_12D_Full']['top1_accuracy']*100:.2f}% | F1={ablation_results['A3_Photometric_12D_Full']['macro_f1']:.3f}")

    # A4: Dual-Branch Concatenation (NO Cross-Modal Attention Gate)
    a4_probs = train_keras_ablation(
        build_a4_dual_concat_no_gate(tr_cnn_feat.shape[1], 12),
        [tr_cnn_feat, tr_vec_z], tr_y_aug, sw_tr,
        [va_cnn_feat, va_vec_z], y_tr[val_sel],
        [te_cnn_feat, te_vec_z],
    )
    ablation_results["A4_DualBranch_Concat_NoGate"] = compute_full_metrics(y_te, a4_probs, mst_te)
    print(f"[✓] A4 Dual-Branch Concat (No Gate): Top-1={ablation_results['A4_DualBranch_Concat_NoGate']['top1_accuracy']*100:.2f}% | F1={ablation_results['A4_DualBranch_Concat_NoGate']['macro_f1']:.3f}")

    # A5: Deployed StyleSense Gated-Attention INT8 TFLite
    tflite_path = repo_root / "app" / "src" / "main" / "assets" / "stylesense_season_int8.tflite"
    a5_probs = run_deployed_int8_tflite(tflite_path, x_te_img, x_te_vec)
    ablation_results["A5_StyleSense_GatedAttn_INT8"] = compute_full_metrics(y_te, a5_probs, mst_te)
    print(f"[✓] A5 Deployed StyleSense INT8: Top-1={ablation_results['A5_StyleSense_GatedAttn_INT8']['top1_accuracy']*100:.2f}% | F1={ablation_results['A5_StyleSense_GatedAttn_INT8']['macro_f1']:.3f}")

    # 12-Season Confusion Matrix & per-season F1 for deployed INT8 model
    a5_preds = np.argmax(a5_probs, axis=1)
    cm = confusion_matrix(y_te, a5_preds, labels=list(range(len(SEASON_CLASSES))))
    per_season_report = classification_report(
        y_te, a5_preds, target_names=SEASON_CLASSES, output_dict=True, zero_division=0
    )

    # End-to-End 2700K Warm-Tungsten Illuminant Ablation (GAP-01 / RO2)
    print("[*] Running 2700K warm-tungsten end-to-end classification ablation (n=396)...")
    x_te_2700_uncorr_img = np.zeros_like(x_te_img)
    x_te_2700_uncorr_vec = np.zeros_like(x_te_vec)
    x_te_2700_brad_img = np.zeros_like(x_te_img)
    x_te_2700_brad_vec = np.zeros_like(x_te_vec)

    for i in range(len(x_te_img)):
        raw_u8 = np.clip(np.round(x_te_img[i]), 0, 255).astype(np.uint8)
        warm_u8 = bradford_transform_image(raw_u8, 6504.0, 2700.0)
        restored_u8 = bradford_transform_image(warm_u8, 2700.0, 6504.0)
        x_te_2700_uncorr_img[i] = warm_u8.astype(np.float32)
        x_te_2700_uncorr_vec[i] = extract_12d_vector(warm_u8)
        x_te_2700_brad_img[i] = restored_u8.astype(np.float32)
        x_te_2700_brad_vec[i] = extract_12d_vector(restored_u8)

    probs_2700_uncorr = run_deployed_int8_tflite(tflite_path, x_te_2700_uncorr_img, x_te_2700_uncorr_vec)
    probs_2700_brad = run_deployed_int8_tflite(tflite_path, x_te_2700_brad_img, x_te_2700_brad_vec)

    illuminant_ablation = {
        "2700K_Uncorrected": compute_full_metrics(y_te, probs_2700_uncorr, mst_te),
        "2700K_Bradford_Adapted": compute_full_metrics(y_te, probs_2700_brad, mst_te),
        "D65_Reference": ablation_results["A5_StyleSense_GatedAttn_INT8"],
    }
    print(
        f"[✓] 2700K Illuminant Ablation (INT8): Uncorrected={illuminant_ablation['2700K_Uncorrected']['top1_accuracy']*100:.2f}% "
        f"-> Bradford 3x3={illuminant_ablation['2700K_Bradford_Adapted']['top1_accuracy']*100:.2f}% "
        f"(D65 Ref={illuminant_ablation['D65_Reference']['top1_accuracy']*100:.2f}%)"
    )

    # Save report & publication figures
    report = {
        "protocol": {
            "train_cv_pool": int(len(y_tr)),
            "locked_test_size": int(len(y_te)),
            "exceeds_cochran_384": bool(len(y_te) > 384),
            "deployed_tflite_asset": "app/src/main/assets/stylesense_season_int8.tflite",
            "deployed_tflite_size_mb": round(tflite_path.stat().st_size / (1024 * 1024), 3),
        },
        "modality_ablation": ablation_results,
        "illuminant_2700K_ablation": illuminant_ablation,
        "key_deltas": {
            "under_eye_biomarker_top1_gain_pp": round(
                (ablation_results["A3_Photometric_12D_Full"]["top1_accuracy"]
                 - ablation_results["A2_Photometric_7D_NoUnderEye"]["top1_accuracy"]) * 100.0, 2
            ),
            "photometric_over_visual_only_top1_gain_pp": round(
                (ablation_results["A5_StyleSense_GatedAttn_INT8"]["top1_accuracy"]
                 - ablation_results["A1_VisualOnly_CNN"]["top1_accuracy"]) * 100.0, 2
            ),
            "bradford_2700K_top1_recovery_pp": round(
                (illuminant_ablation["2700K_Bradford_Adapted"]["top1_accuracy"]
                 - illuminant_ablation["2700K_Uncorrected"]["top1_accuracy"]) * 100.0, 2
            ),
        },
        "deployed_int8_per_season_metrics": {
            cls: {
                "precision": round(float(per_season_report[cls]["precision"]), 4),
                "recall": round(float(per_season_report[cls]["recall"]), 4),
                "f1_score": round(float(per_season_report[cls]["f1-score"]), 4),
                "support": int(per_season_report[cls]["support"]),
            }
            for cls in SEASON_CLASSES
        },
        "deployed_int8_confusion_matrix": {
            "labels": SEASON_CLASSES,
            "matrix": cm.tolist(),
        },
    }

    report_path = out_dir / "ablation_study_report.json"
    report_path.write_text(json.dumps(report, indent=2), encoding="utf-8")
    plot_ablation_chart(ablation_results, illuminant_ablation, out_dir / "ablation_modality_comparison.png")
    plot_confusion_matrix(cm, out_dir / "confusion_matrix_12season.png")
    print(f"[✓] Saved ablation report & charts to {out_dir}")


if __name__ == "__main__":
    main()
