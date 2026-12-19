# oops! Manhwa AI — Android project

Android app built with Kotlin and Jetpack Compose. Version 0.4.0.

## Current features
- Create folders and chapters; import multiple page images and save the library locally.
- Open an imported page in the editor.
- ML Kit Latin and Korean OCR text-region detection.
- **LaMa ONNX inpainting on-device** for OCR-selected regions and manual brush masks.
- **Clean an entire chapter**: processes its pages sequentially, saves cleaned PNG copies separately, keeps the originals untouched, shows progress, and allows stopping. Re-running skips pages that already have saved cleaned copies.
- Large pages are processed in overlapping 512×512 tiles to keep the original page dimensions.
- Arabic text/bubble editor: manually position the text on the page, choose oval/transparent/rectangular bubble, adjust bubble width and font size, then commit the text to the image.
- ML Kit English-to-Arabic translation (downloads the language model on first use; internet required).
- Export edited pages as PNG and restore the original image.
- GitHub Actions workflow builds a debug APK artifact.

## LaMa model
The first inpainting operation downloads `lama_fp16w.onnx` (about 106 MB) from the public Hugging Face model repository into the app's private files directory. The app verifies the model SHA-256 before loading it with ONNX Runtime for Android. Inference is performed locally on the device; the page images are not uploaded to a server by this inpainting engine.

Model: [`HiggityPiggity/lama-onnx-fp16`](https://huggingface.co/HiggityPiggity/lama-onnx-fp16), derived from the LaMa big-lama ONNX export. Model license: Apache-2.0. The model uses fixed 512×512 inputs, RGB floats in 0–1 with masked pixels zeroed, a separate binary mask, and RGB output in 0–255.

## Important limitations
- LaMa is now wired as the inpainting engine in source code, but this project has **not yet been compiled or run on a physical Android device** in this environment. Verify the ONNX Runtime model load and first inference in GitHub Actions / on-device before relying on it.
- The model download requires internet on first use and about 106 MB of storage. Processing a long chapter can take substantial time and battery, depending on the phone.
- OCR can mistake sound effects or decorative lettering for text. Inspect cleaned pages before using them; OCR is not a perfect bubble-only detector.
- The bubble editor currently supports one text block at a time. It allows manual positioning and basic bubble shapes, but it does not automatically detect bubble boundaries or provide a full professional multi-bubble typesetting system.
- OCR currently detects Latin and Korean text. Other writing systems may need additional OCR models.

## Build
Open this folder in Android Studio with JDK 17 and Android SDK 35, then allow Gradle sync and build the debug APK.

Or push the project to GitHub. The workflow at `.github/workflows/build-apk.yml` builds `app-debug.apk`; download it from the workflow run's Artifacts section.
