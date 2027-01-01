# 历史 YSM 二进制解码对齐

日期：2026-12-12。范围为解压后的 v1–32 历史容器和其到 YSMU 同步载荷的交接。

## 上游依据

Java 上游没有同名反序列化器；

- tmp/YesSteveModel-dev-1.20/src/main/java/com/elfmcys/ysm/natives/legacy/NativeLegacyImporter.java:49–60 将输入交给 native。
- tmp/YesSteveModel-Native-dev/modules/legacy/src/v3/container/decoder.cc:1786–1795：只接纳 1–32，1–18 为旧家族，19–32 为新家族。
- decoder.cc:1352–1573：旧家族的功能列表、可选几何/动画/控制器、纹理、哈希表、独立信息记录与导出记录。
- decoder.cc:1331–1342,1575–1672：v1 纹理名称规范化、仅有纹理时也创建箭目标、缺失资源的哈希不解引用。
- decoder.cc:1706–1743：只有 main 几何的 extra_info 参与缺失信息回退；显式 info 存在而 metadata 缺失时不回退。
- decoder.cc:390–491：v5 直接存 quad，几何末尾包含 global cube count；几何的 script 是 map + initialize/pre_animation 两个 vector。
- decoder.cc:495–599：四个独立可选动画值，声音关键帧从 v11 开始。
- decoder.cc:614–695：v15 前 blend transition 是裸 float；控制器 sound_effects 从 v28 开始；动画条目和转移条目是允许重复名称的有序 vector。
- decoder.cc:848–906：图像编码/帧数从 v23 开始；此前为静态 RGBA。
- decoder.cc:961–1002：height 在 width 前；按钮 v12，render_layers_first v8，all_cutout v13，disable_preview_rotation v14，gui_no_lighting v17，GUI 图名 v20，merge_multiline_expr v32。
- decoder.cc:1124–1272：v27 前先 projectile map、v21 起再 vehicle map；替换控制器 v22 起存在；v27 起改为两个 vector 并携带完整 match vector；player 是可选值。
- decoder.cc:1567–1572,1266–1271,1819–1852：可选 export 内含时间戳；现代容器尾部独立 order_info 字符串；禁止尾随字节。
- decoder.cc:88–135,216–315：规范 varint、严格布尔/optional 标签、UTF-8、重复 map key 和集合/字节预算。
- decoder.cc:775–844：忽略未知声音，损坏的支持格式声音拒绝；复用现有 SupportedAudioProbe。
- v3/container/image.cc:59–98：图像维度、静态帧、RGBA 字节数、编码与实际尺寸一致性。
- v3/conversion/projector.cc:997–1017：头像按作者名匹配，剩余头像拒绝。
- v3/conversion/projector.cc:486–515：动画类型 8 使用 swem 域；真实文件和 baked 回读均保留这一身份。
- modules/test/src/legacy_historical_decoder_test.cc:43–373：独立 wire 夹具写法与各历史分支。

## 实现

YSMBinaryDeserializer 的单参数入口交给 HistoricalYsmDecoder；双参数入口继续读取 YSMU 的 baked sync 布局。删除旧的真实文件三段推测布局；不再把将来版本当 v32 猜读。

历史文件采用上游字段顺序和版本门槛；解析后才按上游投影拥有者归属资源。不能匹配作者的头像不再被自行保留为 extra avatar。构造/自动关闭读取失败时归还缓冲；keep-open 调用者继续用 try-with-resources 管理，并调用 parseYSMFooter 完成尾部与剩余字节检查。

历史几何脚本、动画 start_delay/loop_delay/override_previous 保留为原始记录，但不激活额外运行时语义：当前上游 projector.cc:274–310 和几何投影同样没有消费这些字段。YSMU 原有 baked 布局仍使用原有占位字段。

同步载荷仍采用原有宽高顺序、每动画 anim_speed/anim_time_update 和传输 footer；这些是移植架构的协议，不能用上游真实文件布局替换。现有 count+string 布局用于保留全部 match；控制器重复条目使用有序列表传过序列化器和 JSON 适配器。按钮原来的零字节是空 sound 字符串的长度，并非 padding。

OPEN_YSM_BAKE_VERSION 15→16，使旧错误解析结果重烘焙；普通单 match/无重复控制器/空 sound 的 wire 形状不变。服务器和客户端应一起更新，已有旧客户端不理解多 match 的完整含义。

1.7.10 使用现有 Java 图像解码器验证编码数据，继续由现有图像桥转为 PNG；不复制上游 native 的 ZTX 编码/GUI 图像重采样输出。这属于平台/资源发布架构差异。此项不声称得到与上游编码产物相同的字节。

## 验证

独立 HistoricalBinaryCheck：全部 1–32 版本、export 有/无、空 optional、缺失资源的孤立哈希、texture-only arrow、main extra_info、非空脚本、动画 optional、重复控制器条目、替换类型顺序/完整 match、原始 RGBA、截断、尾随输入、未来版本、非法 varint/UTF-8/重复 map key/无主头像。另检查生产同步序列化回读和本地真实 .ysm 样本。

执行结果：

- 最终离线本地 gradlew：spotlessApply、compileJava、historicalBinaryCheck 全部通过，BUILD SUCCESSFUL in 55s，退出码 0。
- HistoricalBinaryCheck：1173 PASS、0 FAIL；独立覆盖全部 1–32 版本，生产同步交接通过。
- 实际解密并完整读取 12 个本地 .ysm：全部通过，实际格式覆盖 1、4、9、15、26、28；包括 LaPluma2.5.3、芙宁娜 v3.14、幽兰戴尔2.1、飞鸟马时等。
- 交叉回归：portReviewCheck 58 PASS、0 FAIL；handLoopCheck 62 PASS、0 FAIL，其中 LaPluma 的 origin 和 export footer 对齐通过。
- git diff --check 通过；无暂存、无提交。前一轮渲染修复保持原有未提交状态。
- 完整日志：tmp/binary-review/final-validation.log；交叉回归日志：tmp/binary-review/validation-r3.log。

本轮没有启动游戏 Debug Capture；验证对象为二进制输入、资源归属、同步序列化交接和编译，不据此声称覆盖全部模型的最终游戏画面。
