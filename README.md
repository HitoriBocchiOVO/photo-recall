# photo-recall（照片时间胶囊）

> 打开就能看到"过去的今天"，零输入、零决策。定位不是云相册，是回忆触发器。

## 当前状态：**骨架阶段**

- 后端可编译、可启动，接口契约已按 `03-API-接口清单.md` 全部占位（除 `/api/health` 外均返回 `code=5000 接口尚未实现`）
- 前端原型可看（H5），三页已跑通：那年今日 / 时间线 / 大图
- 业务实现按 `04-PLAN-阶段计划与验收判据.md` 逐任务交付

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

photo-recall-web/                  前端（原型 → uni-app）
└─ prototype/index.html              三页可点原型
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
cd photo-recall-web/prototype
python -m http.server 5177 --bind 127.0.0.1
# 浏览器打开 http://127.0.0.1:5177/
```

## 设计约束（别破坏）

1. **只存缩略图**，原图永不落地（决策 D-001，成本模型的地基）
2. **分页只用游标**，接口不提供 offset
3. **去重先判定后上传**：命中的照片一个字节都不传
4. 接口成败只看 `code`，HTTP 恒 200
