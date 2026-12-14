# syntax=docker/dockerfile:1
# 知源知识库（grounded-kb）多阶段镜像
#
# 构建上下文必须是仓库根目录（backend/docker-compose.yml 中 build.context: ..）：
#   docker build -f backend/Dockerfile -t grounded-kb-app .
#
# 三个阶段：
#   1) frontend-build : node:20-alpine + pnpm，构建 frontend/dist
#   2) backend-build  : maven:3.9-eclipse-temurin-21，打包可执行 jar（含 eval/report.json 资源）
#   3) runtime        : eclipse-temurin:21-jre-alpine，非 root 运行，jar + 前端 dist 同镜像
#
# 国内网络/镜像拉取受限时可在构建时覆盖（compose 里对应 DOCKER_NODE_IMAGE / DOCKER_MAVEN_IMAGE / DOCKER_JRE_IMAGE）：
#   docker build -f backend/Dockerfile \
#     --build-arg NODE_IMAGE=docker.1ms.run/library/node:20-alpine \
#     --build-arg MAVEN_IMAGE=docker.1ms.run/library/maven:3.9-eclipse-temurin-21 \
#     --build-arg JRE_IMAGE=eclipse-temurin:21-jre-alpine \
#     --build-arg NPM_REGISTRY=https://registry.npmmirror.com \
#     --build-arg MAVEN_MIRROR_URL=https://maven.aliyun.com/repository/public \
#     -t grounded-kb-app .

ARG NODE_IMAGE=node:20-alpine
ARG MAVEN_IMAGE=maven:3.9-eclipse-temurin-21
ARG JRE_IMAGE=eclipse-temurin:21-jre-alpine

# ---------------------------------------------------------------------------
# 1. 前端构建：pnpm-lock.yaml（lockfileVersion 9.0）→ frontend/dist
# ---------------------------------------------------------------------------
FROM ${NODE_IMAGE} AS frontend-build

# pnpm 版本；corepack 不可用或 pnpm 安装失败时自动回退 npm
ARG PNPM_VERSION=10.30.3
# 可选：npm 镜像源（留空则用官方源）
ARG NPM_REGISTRY=

# CI=true：禁止 pnpm 交互式提问（构建环境没有 TTY）
ENV CI=true

WORKDIR /build/frontend

# 先只拷贝依赖清单：源码变更不会让依赖安装层失效
COPY frontend/package.json frontend/pnpm-lock.yaml ./

RUN set -eux; \
    if [ -n "${NPM_REGISTRY}" ]; then \
        export npm_config_registry="${NPM_REGISTRY}"; \
        export COREPACK_NPM_REGISTRY="${NPM_REGISTRY}"; \
    fi; \
    corepack enable; \
    if corepack prepare "pnpm@${PNPM_VERSION}" --activate && pnpm install --frozen-lockfile; then \
        touch /tmp/use-pnpm; \
    else \
        echo "WARN: pnpm 不可用或安装失败，回退 npm install"; \
        rm -rf node_modules; \
        npm install --no-audit --no-fund; \
    fi

COPY frontend/ ./

RUN set -eux; \
    if [ -n "${NPM_REGISTRY}" ]; then export npm_config_registry="${NPM_REGISTRY}"; fi; \
    if [ -f /tmp/use-pnpm ]; then pnpm build; else npm run build; fi; \
    test -f dist/index.html

# ---------------------------------------------------------------------------
# 2. 后端构建：Maven 打包（依赖层缓存）
# ---------------------------------------------------------------------------
FROM ${MAVEN_IMAGE} AS backend-build

# 可选：Maven 镜像仓库（留空则用 Maven Central）；设置后写入构建容器内 settings.xml
ARG MAVEN_MIRROR_URL=

WORKDIR /build

COPY backend/pom.xml ./

RUN set -eux; \
    if [ -n "${MAVEN_MIRROR_URL}" ]; then \
        mkdir -p /root/.m2; \
        printf '%s\n' \
            '<settings xmlns="http://maven.apache.org/SETTINGS/1.0.0">' \
            '  <mirrors>' \
            '    <mirror>' \
            '      <id>build-mirror</id>' \
            '      <mirrorOf>*</mirrorOf>' \
            '      <url>'"${MAVEN_MIRROR_URL}"'</url>' \
            '    </mirror>' \
            '  </mirrors>' \
            '</settings>' > /root/.m2/settings.xml; \
    fi; \
    mvn -B -ntp -DskipTests dependency:go-offline || true

# 只拷贝主代码 + 评测报告（pom 中配置为 classpath:eval/report.json，容器内报告接口可兜底读取）；
# 测试代码由 CI 运行，不进镜像构建，避免把 Testcontainers 等测试依赖拖进镜像构建阶段
COPY backend/src/main ./src/main
COPY backend/eval/report.json ./eval/report.json

RUN mvn -B -ntp -DskipTests package

# ---------------------------------------------------------------------------
# 3. 运行阶段：非 root + 本地磁盘存储默认值 + 健康检查
# ---------------------------------------------------------------------------
FROM ${JRE_IMAGE} AS runtime

# 容器内默认配置：
# - 静态资源：镜像内 /app/frontend/dist（主）+ jar 内 classpath:/static/（兜底）
# - 文件存储：默认本地磁盘（/app/data/documents，挂卷 /app/data 持久化上传原件），无需 OSS 凭据；
#   需要阿里云 OSS 时在部署环境覆盖 STORAGE_TYPE=oss、OSS_ENABLED=true 并提供 OSS 凭据
ENV SPRING_WEB_RESOURCES_STATIC_LOCATIONS="file:/app/frontend/dist/,classpath:/static/" \
    STORAGE_LOCAL_PATH=/app/data/documents \
    STORAGE_TYPE=local \
    OSS_ENABLED=false \
    TZ=Asia/Shanghai

WORKDIR /app

# 非 root 用户 app（alpine 基础镜像自带 adduser/addgroup/wget）
RUN set -eux; \
    addgroup -S app; \
    adduser -S -D -H -h /app -s /sbin/nologin -G app app; \
    mkdir -p /app/data/documents /app/frontend/dist; \
    chown -R app:app /app

COPY --from=backend-build --chown=app:app /build/target/grounded-kb-*.jar /app/app.jar
COPY --from=frontend-build --chown=app:app /build/frontend/dist/ /app/frontend/dist/

USER app

EXPOSE 8080

# 轻量健康端点 GET /health（HealthController 固定返回 {"status":"UP"}，不依赖 actuator 细节暴露）
HEALTHCHECK --interval=15s --timeout=5s --start-period=60s --retries=5 \
    CMD wget -qO- http://127.0.0.1:8080/health > /dev/null 2>&1 || exit 1

ENTRYPOINT ["java","-XX:MaxRAMPercentage=75.0","-jar","/app/app.jar"]
