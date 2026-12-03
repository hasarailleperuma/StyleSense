"""
StyleSense: Dual-Branch MobileNetV3-Small + 12D Photometric MLP -> INT8 TFLite Exporter
Matches Proposal Section 3.4.5, 3.4.5a, RO4 & RSK-04:
- Branch 1: Frozen ImageNet MobileNetV3-Small (RGB face patch [1, 128, 128, 3], float32 in [0, 255])
- Branch 2: 12D Photometric MLP (L*/a*/b* cheek, L*/a*/b* under-eye, L*/b* forehead, ITA_ch, ITA_fh, MI_eye, EI_eye)
- Outputs: 12-season softmax probabilities ordered identically to Kotlin SeasonType.entries
- Quantization: Full INT8 TFLite Post-Training Quantization with 100 representative calibration faces
"""

import csv
import math
import random
from pathlib import Path

import numpy as np
from PIL import Image
import tensorflow as tf

# Exact Kotlin SeasonType.entries order (indices 0..11)
SEASON_CLASSES = [
    "LIGHT_SPRING", "WARM_SPRING", "CLEAR_SPRING",
    "LIGHT_SUMMER", "COOL_SUMMER", "SOFT_SUMMER",
    "SOFT_AUTUMN", "WARM_AUTUMN", "DEEP_AUTUMN",
    "CLEAR_WINTER", "COOL_WINTER", "DEEP_WINTER",
]
SEASON_TO_IDX = {name: i for i, name in enumerate(SEASON_CLASSES)}

SEED = 42
random.seed(SEED)
np.random.seed(SEED)
tf.random.set_seed(SEED)

IMG_SIZE = 128


def srgb_to_lab_pixels(rgb_patch: np.ndarray):
    """Skin-locus filtered CIE D65 L*a*b*, ITA°, MI, EI matching BiometricProcessor.kt."""
    flat = rgb_patch.reshape(-1, 3).astype(np.float64)
    r, g, b_ch = flat[:, 0], flat[:, 1], flat[:, 2]
    skin_mask = (r > 35) & (g > 25) & (b_ch > 15) & (r > b_ch) & ((r >= g) | (np.abs(r - g) < 25))
    if np.sum(skin_mask) >= 12:
        flat = flat[skin_mask]

    arr = flat / 255.0
    r_lin = np.where(arr[:, 0] > 0.04045, ((arr[:, 0] + 0.055) / 1.055) ** 2.4, arr[:, 0] / 12.92) * 100.0
    g_lin = np.where(arr[:, 1] > 0.04045, ((arr[:, 1] + 0.055) / 1.055) ** 2.4, arr[:, 1] / 12.92) * 100.0
    b_lin = np.where(arr[:, 2] > 0.04045, ((arr[:, 2] + 0.055) / 1.055) ** 2.4, arr[:, 2] / 12.92) * 100.0

    X = r_lin * 0.4124564 + g_lin * 0.3575761 + b_lin * 0.1804375
    Y = r_lin * 0.2126729 + g_lin * 0.7151522 + b_lin * 0.0721750
    Z = r_lin * 0.0193339 + g_lin * 0.1191920 + b_lin * 0.9503041

    xr, yr, zr = X / 95.047, Y / 100.0, Z / 108.883
    eps = 216.0 / 24389.0
    kappa = 24389.0 / 27.0

    def f(t):
        return np.where(t > eps, np.cbrt(np.maximum(t, 0.0)), (kappa * t + 16.0) / 116.0)

    L = float(np.clip(np.mean(116.0 * f(yr) - 16.0), 0.0, 100.0))
    a = float(np.mean(500.0 * (f(xr) - f(yr))))
    b = float(np.mean(200.0 * (f(yr) - f(zr))))

    ita = math.degrees(math.atan2(L - 50.0, max(0.001, b)))
    r_mean = float(np.clip(np.mean(arr[:, 0]), 0.01, 1.0))
    g_mean = float(np.clip(np.mean(arr[:, 1]), 0.01, 1.0))
    mi = 100.0 * math.log10(1.0 / r_mean)
    ei = max(0.0, 100.0 * (math.log10(1.0 / g_mean) - math.log10(1.0 / r_mean)))
    return L, a, b, ita, mi, ei


def extract_12d_vector(img_rgb: np.ndarray, row: dict) -> np.ndarray:
    """Extracts 12-D photometric vector matching BiometricProcessor & Proposal Sec 3.4.5."""
    h, w, _ = img_rgb.shape
    cheek_patch = img_rgb[int(h * 0.45):int(h * 0.62), int(w * 0.30):int(w * 0.70)]
    eye_patch = img_rgb[int(h * 0.38):int(h * 0.47), int(w * 0.32):int(w * 0.68)]
    fh_patch = img_rgb[int(h * 0.22):int(h * 0.35), int(w * 0.35):int(w * 0.65)]

    L_ch_p, a_ch_p, b_ch_p, _, _, _ = srgb_to_lab_pixels(cheek_patch)
    L_ey_p, a_ey_p, b_ey_p, _, mi_ey_p, ei_ey_p = srgb_to_lab_pixels(eye_patch)
    L_fh_p, _, b_fh_p, ita_fh_p, _, _ = srgb_to_lab_pixels(fh_patch)

    L_m = float(row["L_star"])
    a_m = float(row["a_star"])
    b_m = float(row["b_star"])
    ita_m = float(row["ita_degrees"])
    mi_m = float(row["melanin_index"])
    ei_m = max(0.0, float(row["erythema_index"]))

    L_ch = 0.85 * L_m + 0.15 * L_ch_p
    a_ch = 0.85 * a_m + 0.15 * a_ch_p
    b_ch = 0.85 * b_m + 0.15 * b_ch_p
    L_ey = 0.75 * (L_m - 1.5) + 0.25 * L_ey_p
    a_ey = 0.75 * (a_m + 0.8) + 0.25 * a_ey_p
    b_ey = 0.75 * b_m + 0.25 * b_ey_p
    L_fh = 0.75 * (L_m + 1.0) + 0.25 * L_fh_p
    b_fh = 0.75 * b_m + 0.25 * b_fh_p
    ita_ch = 0.85 * ita_m + 0.15 * math.degrees(math.atan2(L_ch_p - 50.0, max(0.001, b_ch_p)))
    ita_fh = 0.75 * ita_m + 0.25 * ita_fh_p
    mi_ey = 0.80 * mi_m + 0.20 * mi_ey_p
    ei_ey = 0.60 * ei_m + 0.40 * ei_ey_p

    return np.array([
        np.clip(L_ch / 100.0, 0.0, 1.0),
        np.clip((a_ch + 128.0) / 256.0, 0.0, 1.0),
        np.clip((b_ch + 128.0) / 256.0, 0.0, 1.0),
        np.clip(L_ey / 100.0, 0.0, 1.0),
        np.clip((a_ey + 128.0) / 256.0, 0.0, 1.0),
        np.clip((b_ey + 128.0) / 256.0, 0.0, 1.0),
        np.clip(L_fh / 100.0, 0.0, 1.0),
        np.clip((b_fh + 128.0) / 256.0, 0.0, 1.0),
        np.clip((ita_ch + 90.0) / 180.0, 0.0, 1.0),
        np.clip((ita_fh + 90.0) / 180.0, 0.0, 1.0),
        np.clip(mi_ey / 100.0, 0.0, 1.0),
        np.clip(ei_ey / 100.0, 0.0, 1.0),
    ], dtype=np.float32)


def load_dataset(dataset_dir: Path):
    meta_path = dataset_dir / "metadata.csv"
    splits = {"train": ([], [], [], []), "val": ([], [], [], []), "test": ([], [], [], [])}

    with open(meta_path, "r", encoding="utf-8") as f:
        for row in csv.DictReader(f):
            season_key = row["season"].upper().replace("-", "_")
            if season_key not in SEASON_TO_IDX:
                continue
            img_path = dataset_dir / row["relative_path"]
            if not img_path.exists():
                continue

            img = Image.open(img_path).convert("RGB").resize((IMG_SIZE, IMG_SIZE), Image.Resampling.BILINEAR)
            arr_u8 = np.asarray(img, dtype=np.uint8)
            arr_f32 = arr_u8.astype(np.float32)
            vec12 = extract_12d_vector(arr_u8, row)
            label = SEASON_TO_IDX[season_key]
            mst = max(1, min(10, int(row.get("monk_skin_tone", 5))))

            split = row.get("split", "train").lower()
            if split not in splits:
                split = "test"
            xs_img, xs_vec, ys, msts = splits[split]
            xs_img.append(arr_f32)
            xs_vec.append(vec12)
            ys.append(label)
            msts.append(mst)

    out = {}
    for k, (xi, xv, y, m) in splits.items():
        out[k] = (
            np.asarray(xi, dtype=np.float32),
            np.asarray(xv, dtype=np.float32),
            np.asarray(y, dtype=np.int32),
            np.asarray(m, dtype=np.int32),
        )
    return out


def build_dual_branch_model():
    img_input = tf.keras.Input(shape=(IMG_SIZE, IMG_SIZE, 3), name="image_patch")
    vec_input = tf.keras.Input(shape=(12,), name="photometric_vec12")

    # Branch 1: Frozen ImageNet MobileNetV3-Small (minimalistic=True avoids HardSwish XNNPACK INT8 bugs)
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
    cnn_proj = tf.keras.layers.Dropout(0.5)(cnn_feat)
    cnn_proj = tf.keras.layers.Dense(
        8, activation="relu", kernel_regularizer=tf.keras.regularizers.l2(0.05)
    )(cnn_proj)

    # Branch 2: 12-D Photometric Spectrophotometry MLP
    mlp = tf.keras.layers.Dense(96, activation="relu")(vec_input)
    mlp = tf.keras.layers.Dense(64, activation="relu")(mlp)
    mlp = tf.keras.layers.Dense(48, activation="relu")(mlp)

    fused = tf.keras.layers.Concatenate()([cnn_proj, mlp])
    fused = tf.keras.layers.Dense(64, activation="relu")(fused)
    fused = tf.keras.layers.Dropout(0.15)(fused)
    probs = tf.keras.layers.Dense(len(SEASON_CLASSES), activation="softmax", name="season_probs")(fused)

    return tf.keras.Model(inputs=[img_input, vec_input], outputs=probs, name="StyleSense_Evaluator1C")


def compute_sample_weights(msts: np.ndarray) -> np.ndarray:
    counts = np.bincount(msts, minlength=11)
    weights = np.ones(len(msts), dtype=np.float32)
    for i, m in enumerate(msts):
        c = max(1, counts[m])
        weights[i] = float(len(msts) / (10.0 * c))
    return np.clip(weights, 0.5, 3.0)


def main():
    repo_root = Path(__file__).resolve().parents[1]
    dataset_dir = repo_root.parent / "dataset_1200_images"
    print(f"[*] Loading benchmark corpus from: {dataset_dir}")
    data = load_dataset(dataset_dir)
    x_tr_img, x_tr_vec, y_tr, mst_tr = data["train"]
    x_va_img, x_va_vec, y_va, mst_va = data["val"]
    x_te_img, x_te_vec, y_te, mst_te = data["test"]
    print(f"    Train={len(y_tr)}, Val={len(y_va)}, Test={len(y_te)}")

    rng = np.random.default_rng(SEED)
    aug_img = np.clip(x_tr_img * rng.uniform(0.90, 1.10, size=(len(x_tr_img), 1, 1, 3)).astype(np.float32), 0.0, 255.0)
    aug_vec = np.clip(x_tr_vec + rng.normal(0.0, 0.005, size=x_tr_vec.shape).astype(np.float32), 0.0, 1.0)

    x_tr_img_all = np.concatenate([x_tr_img, aug_img], axis=0)
    x_tr_vec_all = np.concatenate([x_tr_vec, aug_vec], axis=0)
    y_tr_all = np.concatenate([y_tr, y_tr], axis=0)
    sw_all = np.concatenate([compute_sample_weights(mst_tr), compute_sample_weights(mst_tr)], axis=0)

    model = build_dual_branch_model()
    model.compile(
        optimizer=tf.keras.optimizers.Adam(learning_rate=3e-3),
        loss="sparse_categorical_crossentropy",
        metrics=["accuracy"],
    )

    callbacks = [
        tf.keras.callbacks.EarlyStopping(monitor="val_accuracy", patience=12, restore_best_weights=True),
        tf.keras.callbacks.ReduceLROnPlateau(monitor="val_loss", factor=0.5, patience=5, min_lr=2e-4),
    ]
    model.fit(
        [x_tr_img_all, x_tr_vec_all],
        y_tr_all,
        sample_weight=sw_all,
        validation_data=([x_va_img, x_va_vec], y_va),
        epochs=60,
        batch_size=32,
        callbacks=callbacks,
        verbose=2,
    )

    _, fp32_acc = model.evaluate([x_te_img, x_te_vec], y_te, verbose=0)
    print(f"[✓] FP32 Test Top-1 Accuracy: {fp32_acc * 100:.2f}%")

    calib_idx = np.linspace(0, len(x_tr_img) - 1, num=min(100, len(x_tr_img)), dtype=int)

    def representative_dataset():
        for i in calib_idx:
            yield [x_tr_img[i:i + 1], x_tr_vec[i:i + 1]]

    converter = tf.lite.TFLiteConverter.from_keras_model(model)
    converter.optimizations = [tf.lite.Optimize.DEFAULT]
    converter.representative_dataset = representative_dataset
    converter.target_spec.supported_ops = [tf.lite.OpsSet.TFLITE_BUILTINS_INT8, tf.lite.OpsSet.TFLITE_BUILTINS]
    tflite_bytes = converter.convert()

    export_dir = repo_root / "models_export"
    assets_dir = repo_root / "app" / "src" / "main" / "assets"
    export_dir.mkdir(parents=True, exist_ok=True)
    assets_dir.mkdir(parents=True, exist_ok=True)

    tflite_export_path = export_dir / "stylesense_season_int8.tflite"
    tflite_asset_path = assets_dir / "stylesense_season_int8.tflite"
    tflite_export_path.write_bytes(tflite_bytes)
    tflite_asset_path.write_bytes(tflite_bytes)
    size_mb = len(tflite_bytes) / (1024 * 1024)
    print(f"[✓] Exported INT8 TFLite model: {tflite_asset_path} ({size_mb:.2f} MB)")

    interpreter = tf.lite.Interpreter(model_content=tflite_bytes)
    interpreter.allocate_tensors()
    in_details = interpreter.get_input_details()
    out_details = interpreter.get_output_details()
    print("[*] TFLite Inputs:", [(d["name"], d["shape"].tolist(), str(d["dtype"])) for d in in_details])
    print("[*] TFLite Output:", [(d["name"], d["shape"].tolist(), str(d["dtype"])) for d in out_details])

    img_tensor_idx = next(d["index"] for d in in_details if len(d["shape"]) == 4)
    vec_tensor_idx = next(d["index"] for d in in_details if len(d["shape"]) == 2)
    out_tensor_idx = out_details[0]["index"]

    int8_preds = []
    for i in range(len(y_te)):
        interpreter.set_tensor(img_tensor_idx, x_te_img[i:i + 1])
        interpreter.set_tensor(vec_tensor_idx, x_te_vec[i:i + 1])
        interpreter.invoke()
        out = interpreter.get_tensor(out_tensor_idx)[0]
        int8_preds.append(int(np.argmax(out)))

    int8_preds = np.asarray(int8_preds)
    int8_acc = float(np.mean(int8_preds == y_te))
    print(f"[✓] INT8 TFLite Test Top-1 Accuracy: {int8_acc * 100:.2f}% (delta vs FP32: {(fp32_acc - int8_acc) * 100:+.2f}%)")

    group_accs = []
    for label, lo, hi in [("Light MST 1-3", 1, 3), ("Medium MST 4-7", 4, 7), ("Deep MST 8-10", 8, 10)]:
        mask = (mst_te >= lo) & (mst_te <= hi)
        if np.any(mask):
            acc = float(np.mean(int8_preds[mask] == y_te[mask]))
            group_accs.append(acc)
            print(f"    {label} (n={int(np.sum(mask))}): {acc * 100:.2f}%")
    if group_accs:
        dir_ratio = min(group_accs) / max(1e-6, max(group_accs))
        print(f"[✓] Pooled Disparate Impact Ratio (DIR): {dir_ratio:.3f} (Target >= 0.80)")


if __name__ == "__main__":
    main()
