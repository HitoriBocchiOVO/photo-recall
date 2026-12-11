# photo-recall（照片时间胶囊）

> 打开就能看到"过去的今天"，零输入、零决策。定位不是云相册，是回忆触发器。

## 仓库

| 仓库 | 是什么 |
|---|---|
| **photo-recall**（本仓） | 后端：SpringBoot 3.3 / JDK 21 / MySQL，端口 8096 |
| [photo-recall-web](https://github.com/HitoriBocchiOVO/photo-recall-web) | 前端：uni-app(Vue3) + H5 原型，H5 开发端口 5180 |

## 当前状态

已跑通（真实业务逻辑，非占位）：

- 设备注册与鉴权：无账号体系，`/api/device/register` 发 HMAC 签名设备令牌（30 天），`/api/device/heartbeat`
- 导入：`/api/import/check` 先判定去重、命中即一个字节都不传；`/api/upload/one` 落缩略图
- 时间轴：`/api/timeline` 游标分页、`/api/timeline/years` 年份聚合、`/api/photo/{id}/thumb`、照片删除
- 那年今日：`/api/memory/today`、`/api/memory/push/ack`

仍是占位（调用返回 `code=5000 接口尚未实现`）：

- 分片上传：`/api/upload/session`、`/api/upload/complete`
- 相册协作：`/api/album/{albumId}/invite`、`/api/album/join`、`/api/album/{albumId}/timeline`
- 定时任务：`MemoryComputeJob` 回忆预计算、`MemoryPushJob` 推送（骨架，仅打日志）

## 目录

```
photo-recall/                      后端（SpringBoot 3.3 / JDK 21）
├─ src/main/java/com/ysj/photorecall/
│   ├─ common/     信封、错误码、业务异常、全局异常处理
│   ├─ config/     对象存储抽象（local 已实现，oss/minio 待加）、存储配置
│   ├─ job/        回忆预计算、推送（默认关闭）
│   └─ web/        health / device / import / timeline / memory / album / admin
├─ src/main/resources/
│   ├─ application.yml
│   └─ db/schema.sql          ← 7 张表，本地先建库再执行
└─ scripts/start.sh, stop.sh
```

前端在独立仓库 [photo-recall-web](https://github.com/HitoriBocchiOVO/photo-recall-web)，两仓平级放置即可：

```
IdeaProjects/
├─ photo-recall/        ← 本仓（后端）
└─ photo-recall-web/    ← 前端
```

## 本地起后端

```bash
export JAVA_HOME=/c/Users/HP/.jdks/ms-21.0.10
export PATH=$JAVA_HOME/bin:$PATH

# 1) 建库（本机 MySQL）
mysql -uroot -p < src/main/resources/db/schema.sql

# 2) 口令走环境变量，不落配置
export RECALL_DB_PASSWORD='******'

mvn -q -DskipTests package
java -jar target/photo-recall-0.1.0.jar

curl http://127.0.0.1:8096/api/health
# → {"code":0,"msg":"ok","data":{"app":"photo-recall","storageType":"local",...}}
```

## 看前端原型

```bash
cd ../photo-recall-web/prototype
python -m http.server 5177 --bind 127.0.0.1
# 浏览器打开 http://127.0.0.1:5177/
```

## 设计约束（别破坏）

1. **只存缩略图**，原图永不落地（决策 D-001，成本模型的地基）
2. **分页只用游标**，接口不提供 offset
3. **去重先判定后上传**：命中的照片一个字节都不传
4. 接口成败只看 `code`，HTTP 恒 200
