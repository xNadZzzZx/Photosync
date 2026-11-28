"""Builds the on-device face model used by the Android app (assets/facenet.tflite).

FaceNet (Inception-ResNet-v1, 128-number face fingerprint) with the weights from
David Sandberg's facenet project (MIT licence), as packaged by the deepface library
(MIT licence). Converted to TensorFlow Lite with weight quantisation (~23 MB).
Input: 1x160x160x3 float, each face standardised (pixel - mean) / std.
Output: 1x128 float.
"""
import sys

import tensorflow as tf

try:
    from deepface.models.facial_recognition.Facenet import load_facenet128d_model
except ImportError:  # other deepface versions
    from deepface.basemodels.Facenet import loadModel as load_facenet128d_model

out = sys.argv[1] if len(sys.argv) > 1 else "facenet.tflite"
model = load_facenet128d_model()
conv = tf.lite.TFLiteConverter.from_keras_model(model)
conv.optimizations = [tf.lite.Optimize.DEFAULT]
data = conv.convert()
with open(out, "wb") as f:
    f.write(data)
print(f"wrote {out}: {len(data) / 1e6:.1f} MB")
