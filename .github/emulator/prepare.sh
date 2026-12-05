#!/usr/bin/env bash
set -euo pipefail

# A fresh hosted VM owns this AVD and its adb server.
work="$RUNNER_TEMP/clash-ksu"
export ANDROID_AVD_HOME="$work/avd"
mkdir -p "$ANDROID_AVD_HOME"
echo "ANDROID_AVD_HOME=$ANDROID_AVD_HOME" >> "$GITHUB_ENV"
cd "$work"
image="$ANDROID_HOME/system-images/android-35/google_apis_playstore/x86_64"
package='system-images;android-35;google_apis_playstore;x86_64'
export PATH="$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$PATH"
sdkmanager "emulator" "$package"
# KernelSU's module is built for the kernel in revision 9 of this image.
echo "a204606cf2f458540c5437e9ba804b5012acf0a2916d00f099a03e1e553e697e  $image/kernel-ranchu" | sha256sum -c -
echo "bb8cbb36481f2892c29929ed37bf51b904ddfdc796a76476364cd19aebea843b  $image/ramdisk.img" | sha256sum -c -

fetch() {
  curl --fail --silent --show-error --location --retry 3 "$1" -o "$2"
  echo "$3  $2" | sha256sum -c -
}
release=https://github.com/leemikepop/avd-kernelsu-x86_64/releases/download/kernelsu-v3.3.1
fetch "$release/ksud-kernelsu-v3.3.1-x86_64-unknown-linux-musl" ksud 29b50f946a3cc40b04aef3dd587adad227fe0f70edf9c56b02c84479f0b0e954
fetch "$release/a15-api35-6.6_kernelsu-v3.3.1_kernelsu.ko" kernelsu.ko 9cd4ab1591a6299a1a8c49714630bb00fc96c87ec896181791c8e0f989bf225a
fetch "$release/ksuinit-x86_64-kernelsu-v3.3.1" ksuinit 07df433255389dcf015dcec023aabee3d61df82055fa7eb4f66240f5d2c4a9c5
fetch "https://github.com/tiann/KernelSU/releases/download/v3.3.1/KernelSU_v3.3.1_32680-release.apk" manager.apk b4a059ace71de2fa65cc7f12b1c58d55fc23ab25e057ee4230ce779742abe450
chmod +x ksud
./ksud boot-patch -b "$image/ramdisk.img" --ramdisk --arch x86_64 -m kernelsu.ko -i ksuinit \
  --kmi android15-6.6 --allow-shell -o "$work" --out-name ramdisk.img
echo "CLASH_TEST_RAMDISK=$work/ramdisk.img" >> "$GITHUB_ENV"
echo "CLASH_TEST_KSU_MANAGER=$work/manager.apk" >> "$GITHUB_ENV"

# Use the runner's upstream DNS instead of passing systemd-resolved's loopback stub to the guest.
if [[ -r /run/systemd/resolve/resolv.conf ]]; then
  dns=$(awk '$1 == "nameserver" && $2 !~ /^127\./ && $2 != "::1" { print $2; exit }' /run/systemd/resolve/resolv.conf)
  if [[ -n "$dns" ]]; then
    echo "CLASH_TEST_DNS_SERVER=$dns" >> "$GITHUB_ENV"
  fi
fi

echo no | avdmanager create avd --name "$CLASH_TEST_AVD" --package "$package" --device pixel_6
"$ANDROID_HOME/emulator/emulator" -list-avds | grep -Fx "$CLASH_TEST_AVD"
printf 'KERNEL=="kvm", OWNER="%s", GROUP="kvm", MODE="0660", OPTIONS+="static_node=kvm"\n' "$(id -un)" \
  | sudo tee /etc/udev/rules.d/99-clash-emulator-kvm.rules >/dev/null
sudo udevadm control --reload-rules
sudo udevadm trigger --name-match=kvm
sudo udevadm settle
test -r /dev/kvm && test -w /dev/kvm
