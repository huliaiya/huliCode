# 预编译二进制 Provenance 清单

仓库内预编译产物（proot 全套、Alpine rootfs、libtermux）无法从源码在 CI
重建，靠本清单固定其 sha256：CI（`scripts/check-binary-provenance.py`）
核验清单与文件一致，清单外出现新的 `.so`/`.bin` 直接失败，防产物被
悄悄替换。更新任一二进制时，必须在同一提交里更新本清单对应行，并说明
来源（上游项目、版本、构建方式/下载地址）。

来源说明（待补全上游版本与构建记录）：

- `libproot*.so` / `libtawcroot.so`：proot 及其 loader，jniLibs 形式随包分发。
- `alpine-rootfs.bin`：Alpine 容器 rootfs（arm/x86 各一份）。
- `libtermux.so`：Termux 终端组件原生库。

清单（`<sha256>  <path>  <size>`）：

```
f25a96d2846a4bc439093107c1b48a8b0c93dcb411e2cb9cfded6f790b2bc001  app/src/_armAssets/container/arm/alpine-rootfs.bin  3831912
b81e18b39b3950cd0ee52135ec7868a42295f2104b4470892650bd7270a6715a  app/src/_armJniLibs/arm64-v8a/libproot-loader.so  18296
785bfcdd892a90b9728f59fff960af6960405e7afa5c844a30c97c7cb162eccb  app/src/_armJniLibs/arm64-v8a/libproot-loader32.so  18672
6d7085a1a91267f517c9a87201c2489448f48f80776135eee7495b62783573e0  app/src/_armJniLibs/arm64-v8a/libproot.so  302512
a534be9743d8e9cd125c45a7dcafaad58e1fde7620f3625d37d11b70ce93afbd  app/src/_armJniLibs/arm64-v8a/libtawcroot.so  116856
6ea461b0225faad280b7e13df878b30fdd6d969dde25ef05f85a1bcec9033348  app/src/_x86Assets/container/x86/alpine-rootfs.bin  3488138
4a324117c6a16fe996af18ea388191379f5517309e963c80186fd3563a78410a  app/src/_x86JniLibs/x86_64/libproot-loader.so  18344
358ef49b5f810490ae19177bea47f06708d3cf82824761cde1a028a7ed58a8c9  app/src/_x86JniLibs/x86_64/libproot-loader32.so  18292
d86900e91f9dfbbf21a7b5d84604159a51a79c375ffbf1da505dc636beaf0745  app/src/_x86JniLibs/x86_64/libproot.so  298320
ba3b7a179e1a29569a485fec5426736ac5f8eb2e5e4a6cc8653a4c873d26cc43  app/src/_x86JniLibs/x86_64/libtawcroot.so  132920
7b0c875d46d4b4c8e4b3bd760a496080fe2446d3feda7646407463303b1f69be  terminal-emulator/src/main/jniLibs/arm64-v8a/libtermux.so  9464
9f35fb9c41bf25da3a805aa8df4801c416c12925c3962ab15abe095a89447fcb  terminal-emulator/src/main/jniLibs/x86_64/libtermux.so  9496
```
