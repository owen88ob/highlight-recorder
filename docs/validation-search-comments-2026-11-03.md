# 搜索、标签、评论与封面预览验收

日期：2026-11-03。本轮直接实施，新增功能及封面修复已完成主要真实验收；API/Web 已部署，新 debug APK 已安装连接平板。未执行 commit、push、打标签或正式发行，v1.3.0 发行继续暂停。

## 需求到实现与证据

| 用户要求 | 实际交付 | 对应证据 |
| --- | --- | --- |
| 社区搜索视频，全部/标题/标签三选项 | `GET /videos?q=&searchField=all\|title\|tags`；全部匹配标题或标签，空关键词保持原列表。统一 count/items 条件、稳定分页，只查 published，通配符按字面处理 | 真实关键词“检索52cbc0”：API 与浏览器全部均匹配视频14、15，标题只匹配15，标签只匹配14；未公开视频18始终排除。非法模式400、`%_`不成为通配搜索。浏览器实际选择并提交三种范围，显示2/1/1条。 |
| 可删自己的评论，或自己视频下任何评论 | `DELETE /comments/:id` 使用 JWT 和视频互斥，按用户ID及视频归属授权；软删清原文和点赞，保留节点及后代，重复删除不重复扣数 | 临时账号评论作者可删自己的回复；视频作者可删其他人的评论；其他用户403、游客401。数据库重复删除计数不变，删除内容为空。浏览器对新发第五层回复：取消后零DELETE且正文保留；确认后真实DELETE200、显示“评论已删除”，可见数5→4。 |
| 回复能不断回复上一条，持续搭楼 | 每次存真实直接 `parentId`，以 `rootId`索引分页读取线程后代；每条可继续回复，引用上一条作者与摘录，固定缩进避免越深越窄 | 真实API四层回复逐项核对parent链与rootId；超过3条可用后代分页完整读取。浏览器展开全部4条，点第四层的回复后发出第五层，返回201并显示正确@作者/摘录；数据库核验第五层parentId=8/rootId=4。 |
| 第一条评论“首评”，其他不显示#编号 | 根评论保留内部floorNo供首评判断，UI仅显示 `isFirstComment` 的“首评”，不展示#1/#2等；首评删除后保留占位而不转授 | 四种API排序每次均只有同一首评；首评作者删除后仍固定于该墓碑节点，后代保留。浏览器时间倒序、热度升序均可见固定“首评”，无普通楼层编号。 |
| 按时间/热度，各升序或倒序 | 评论与线程后代均支持 `sort=time\|heat`、`order=asc\|desc`；热度定义为点赞数，时间和ID稳定打破平局；切换重置分页 | 新建不同时间/点赞的真实根评论，四组合顺序逐一对拍通过；目标单测另覆盖根、预览、后代的四排序和平局。浏览器操作两个select，热度升序正确且首评不变。 |
| App我的视频每行三列并有搜索 | `LazyVerticalGrid(GridCells.Fixed(3))`，紧凑110dp封面，保留状态、预览、申诉、分享、删除；搜索走服务端全部/标题/标签，查询与刷新、分页、重试联动 | 平板三个卡片同排，UI树左右范围分别40–1070、1085–2115、2130–3160。标签搜索CoverLive返回1条，标题搜索同词返回无匹配，清空恢复列表。API另通过pageSize=1的搜索计数/分页验证，状态测试覆盖分页保留query和切号失效。 |
| App上传打标签，社区展示 | 上传输入最多5标签，每个trim后1–20字，中文/英文逗号或换行解析、去重；tags随owner绑定的不可变快照/WorkData/Ticket提交；关系表存储并返回feed/detail/me/profile/rankings | 平板输入CoverLive,GridTag,CoverLive，添加后显示2/5；真实上传视频19持久化为CoverLive、GridTag。社区浏览器按CoverLive标签搜索命中视频19，卡片显示两个标签；真实API上传视频14也验证trim去重、详情标签及旧记录无标签兼容。 |
| 修复选择封面不能实时预览 | 单源单retriever、conflated串行请求、OPTION_CLOSEST非仅关键帧、缩放最长边480px；发布前校验最新时间，保留上一帧，取消/异常释放资源；预览与上传共用最后有效微秒边界 | 长关键帧间隔的动态素材，平板选0.545s和4.040s后画面不同，裁剪预览图对比MAE=3.159、815像素变化。上传视频19保存coverTime=4.039602，服务器实际封面与同时间重新抽帧MAE=0.0000，与默认1s的MAE=3.2378；真实时间和产物一致。 |

## 代码定位

- 搜索和标签：社区仓 `apps/api/src/modules/videos/query-search.dto.ts`、`video-search.ts:6`、`video-tags.ts:4`；视频/用户列表与上传服务统一使用合同。
- 评论：社区仓 `apps/api/src/modules/interactions/interactions.service.ts:97`（根列表）、`:151`（后代分页）、`:185`（排序）、`:213`（首评）、`:239`（发评论/回复）、`:289`（删除）；`interactions.util.ts:38`负责幂等软删。
- 网页：`apps/web/src/pages/CommunityPage.vue`、`components/VideoCard.vue`、`components/CommentSection.vue`、`pages/PlayPage.vue`、`components/LikeButton.vue`及API类型。
- App：`MyVideosScreen.kt:117`三列；`CommunityRepository/CommunityViewModel/MyVideosState`透传查询与隔离过期响应；`UploadScreen.kt:329`标签冻结、`:415`串行预览；`UploadOptions/UploadScheduler/UploadWorker/dto`保留标签和账号归属。

## 实际构建与测试

- `node .tools/local_feature_checks.cjs api`：Nest build成功，**28个套件、261项测试通过**。
- `node .tools/local_feature_checks.cjs web`及最终Web定向重建：vue-tsc和Vite生产构建成功，142 modules。
- `node .tools/local_feature_checks.cjs android`：最终完整单测与assembleDebug成功，**60项测试，0失败**。新增8项覆盖标签协议/快照、搜索状态与账号失效、封面边界/尺寸等。
- 两仓指定范围 `git diff --check` 通过，仅Git既有LF/CRLF提示。
- 独立只读复核搜索可见性、评论归属/父链/删除、App查询隔离、标签快照和封面资源/时序。发现的网页私有预览退出残留已修复并真实回归，不留已知阻断。

## 部署和补充回归

- 主部署：`deploy/releases/search-comments-20261103-183207`；私有数据库备份 `deploy/data/search-comments-20261103-183207.sql`。保留旧API/Web镜像。
- 增量迁移：`20261103010000_video_tags`新建标签关系表；`20261103020000_comment_threads`新增Comment.root_id并回填原一层回复。无reset/db push，迁移完成。
- 服务器仅安装运行依赖及承载本机已构建产物，没有编译项目源码。主部署输出 `SEARCH_COMMENTS_DEPLOY PASS`。
- 额外修复：PlayPage绑定用户ID、authVersion和loggingOut，同步清空旧详情/播放信息/续签/OG链接并重新鉴权，避免退出后残留私有预览。
- 真实回归发现 `coverUrl=null` 时Artplayer要求poster为字符串，原undefined使初始化失败；已改为 `props.poster ?? ''`。最终Web构建通过并仅Web部署到 `deploy/releases/search-comments-web-20261103-191304`，输出 `SEARCH_WEB_FINAL PASS`。
- 无封面私有视频18重新加载后video元素=1、评论正常；确认退出后video元素和og:video立即为0，页面显示“看不了这条高光／视频不存在”，游客不能继续预览。

## 真实验收环境与输出

- 浏览器本地隔离预览5180，所有业务请求经只绑定127.0.0.1的代理转发真实hrec.top API；没有假造服务端成功。部分浏览器工具点击超时后用同一已定位按钮的DOM事件触发，后续API请求与页面变化均实际核验。
- 平板：25053RP5CC，ADB 0881D092434C1540，v1.3.0/code11的新debug包已安装；Wi-Fi保持本轮开始时的开启状态。沿用用户现有登录，不读取用户密码/令牌。
- `SEARCH_COMMENTS_ACCEPT PASS videoId=14 needle=检索52cbc0 users=4,5,6`。
- `SEARCH_COVER_DEVICE PASS`：标签持久化、指定封面与第五层回复父链验证通过。
- 只操作专用fixture14–18及平板合成素材19，评论为新建测试节点；未操作历史评论或用户历史录像。

## 截图

- [平板一行三列](../.tools/probe/my-videos-three-columns.png)
- [App标签搜索结果](../.tools/probe/my-videos-tag-search.png)
- [0.545秒封面预览](../.tools/probe/cover-preview-early.png)
- [4.040秒封面预览](../.tools/probe/cover-preview-late.png)

## 最终清理与交付边界

- 6条专用测试视频和3个临时账号已删除，关联标签/评论/票据核对为0；源文件、档位、封面、审核帧已逐项检查不存在。
- 输出 `SEARCH_COMMENTS_CLEANUP PASS videos=6 accounts=3 tags/comments/tickets=0`。
- 历史视频6保持uploading，视频11保持published；未删除用户旧记录。
- 平板合成文件及两个MediaStore测试记录已删除，查询无结果；临时预览/代理已停止，私有临时会话及测试密码文件已删除。
- 新APK：`app/build/outputs/apk/debug/app-debug.apk`，已安装平板，未正式发行；主代理未commit/push/tag。
- 未在本轮制造大规模评论、数百层线程、网络长时压力、API26真机、超12条真实App分页、锁屏/旋转快速拖动等压力场景；相关关键分页/状态/边界有自动测试和静态复核。本轮不代表独立取消上传、高负载音画同步或所有历史功能都完成验收。
