#!/bin/bash
# Скрипт для скачивания модели multilingual-e5-small INT8
# Файлы скачиваются из Hugging Face: Xenova/multilingual-e5-small

set -e

MODEL_DIR="models/multilingual-e5-small-int8"
BASE_URL="https://huggingface.co/Xenova/multilingual-e5-small/resolve/main"

echo "Создаю каталог $MODEL_DIR..."
mkdir -p "$MODEL_DIR"

echo "Скачиваю ONNX-модель (INT8, ~118 MB)..."
curl -L -o "$MODEL_DIR/model_int8.onnx" "$BASE_URL/onnx/model_int8.onnx"

echo "Скачиваю tokenizer.json (~17 MB)..."
curl -L -o "$MODEL_DIR/tokenizer.json" "$BASE_URL/tokenizer.json"

echo "Скачиваю tokenizer_config.json..."
curl -L -o "$MODEL_DIR/tokenizer_config.json" "$BASE_URL/tokenizer_config.json"

echo "Скачиваю special_tokens_map.json..."
curl -L -o "$MODEL_DIR/special_tokens_map.json" "$BASE_URL/special_tokens_map.json"

echo "Скачиваю config.json..."
curl -L -o "$MODEL_DIR/config.json" "$BASE_URL/config.json"

echo ""
echo "Готово! Файлы модели размещены в $MODEL_DIR/"
ls -lh "$MODEL_DIR/"
