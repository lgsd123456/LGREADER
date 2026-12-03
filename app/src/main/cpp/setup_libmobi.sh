#!/bin/bash
# Download libmobi source code
# Run this script from app/src/main/cpp/

if [ -d "libmobi" ]; then
    echo "libmobi already exists, skipping download"
    exit 0
fi

echo "Downloading libmobi..."
git clone --depth 1 https://github.com/bfabiszewski/libmobi.git

echo "Done! libmobi source is ready."
