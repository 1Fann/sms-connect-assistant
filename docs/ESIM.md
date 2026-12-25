# 互联 eSIM / CommLink eSIM

## 中文

1. 安装或覆盖升级通讯互联 APK。使用 eSIM 的 Root 安卓手机还需要安装同一 Release 的 `CommLink-eSIM-Bridge-1.2-magisk.zip`，通过 Magisk 安装并重启。
2. 在通讯互联打开「设置 → HTTPS、设备配对、IPv6 诊断 → eSIM 远程管理」，选择授权卡槽。
3. 在 iPhone Safari 打开已配置的短信 HTTPS 地址，在末尾加上 `/esim/`。从分享菜单添加到主屏幕，打开图标并按网页提示在安卓确认配对。
4. 在网页选择卡槽后读取。添加新配置可粘贴运营商激活码或从相册读取 QR 码。仅当运营商要求时输入确认码。
5. 切换或删除前，保持安卓连接有效的 Wi-Fi 并结束通话。删除入口只在未启用的运营商配置上显示。部分激活码只能使用一次。

红米自带 ROM 仅公开 SIM1 的 OMAPI 读卡接口时，可在原 9eSIM App 刷新读卡器，选择 `T-SIM2` 管理卡槽 2。网页读卡前请退出本机 9eSIM 读卡会话。读卡模块和 APK 需使用同一签名。标准短信功能无需读卡模块。

## English

1. Install or upgrade the CommLink APK. On the rooted Android phone that hosts the eSIM, install `CommLink-eSIM-Bridge-1.2-magisk.zip` from the same release using Magisk and reboot.
2. In CommLink's HTTPS and device-pairing settings, open remote eSIM management and authorize the intended slots.
3. Open the configured SMS HTTPS address with `/esim/` appended in iPhone Safari. Add it to the Home Screen, open it, and confirm pairing on Android.
4. Select a slot to read its profiles. To add a profile, paste the carrier activation code or select a QR image. Enter the confirmation code when required by the carrier.
5. Keep Android connected to working Wi-Fi and finish any calls before switching or deleting a profile. Delete is available for inactive carrier profiles. Some activation codes can only be redeemed once.

On Redmi firmware that exposes only SIM1 through OMAPI, refresh the reader list in the official 9eSIM app and choose `T-SIM2` for slot 2. Disconnect the local reader before using web eSIM management. The APK and companion module must use the same signing key. Standard SMS features work without the module.

The companion reader is based on [NekokoLPA2 OTBridge](https://github.com/iebb/NekokoLPA2/tree/main/otbridge). For card-slot and activation-code compatibility, see [9eSIM support](https://www.9esim.com/pages/supported-devices).

