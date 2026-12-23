#!/usr/bin/env python3
import argparse
import wave

import numpy as np
from openwakeword.model import Model


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--audio", required=True)
    parser.add_argument("--models-dir", required=True)
    args = parser.parse_args()

    with wave.open(args.audio, "rb") as wav:
        if (
            wav.getframerate() != 16000
            or wav.getnchannels() != 1
            or wav.getsampwidth() != 2
        ):
            raise ValueError("Test audio must be 16 kHz mono 16-bit PCM")
        samples = np.frombuffer(wav.readframes(wav.getnframes()), dtype="<i2")

    model = Model(
        wakeword_models=[f"{args.models_dir}/hey_jarvis_v0.1.onnx"],
        inference_framework="onnx",
        melspec_model_path=f"{args.models_dir}/melspectrogram.onnx",
        embedding_model_path=f"{args.models_dir}/embedding_model.onnx",
    )
    scores = []
    for offset in range(0, len(samples) - 1279, 1280):
        prediction = model.predict(samples[offset : offset + 1280])
        scores.append(float(prediction["hey_jarvis_v0.1"]))
    print("scores=" + ",".join(f"{score:.9f}" for score in scores))


if __name__ == "__main__":
    main()
