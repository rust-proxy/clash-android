[positional-arguments]
[script('sh')]
generate-bindings *cargo_args:
  set -eu
  android_api=$(sed -n 's/^clashMinSdk=//p' gradle.properties | tr -d '\r')
  test -n "$android_api"
  cd uniffi
  bindings_libs=$(mktemp -d)
  trap 'rm -rf "$bindings_libs"' EXIT
  (
    ndk_env=$(cargo ndk-env -t arm64-v8a --platform "$android_api")
    eval "$ndk_env"
    cargo ndk -t arm64-v8a --platform "$android_api" -o "$bindings_libs" build "$@" -p clash-android-ffi \
      --config "target.aarch64-linux-android.rustflags=['-Lnative=$CARGO_NDK_SYSROOT_LIBS_PATH/$android_api','-Lnative=$CARGO_NDK_SYSROOT_LIBS_PATH']"
  )
  cargo run "$@" -p uniffi-bindgen generate \
    --library "$bindings_libs/arm64-v8a/libclash_android_ffi.so" \
    --language kotlin \
    --out-dir ../core/src/main/java
  rm -f ../core/src/main/java/uniffi/profile_transfer/profile_transfer.kt

build:
  ./gradlew assembleDebug

# Build the standalone KernelSU ZIP for all supported ABIs.
module:
  ./gradlew :app:packageKernelSuModule

# Build an arm64-only debug APK for a physical phone.
phone:
  ./gradlew -PphoneArm64=true :app:assembleDebug

[positional-arguments]
[script("uv", "run", "--no-project", "python")]
test-emulator *args:
  import runpy
  runpy.run_path("traffic-test/emulator", run_name="__main__")
