#!/usr/bin/env groovy

/**
 * FOG v3.0 - notifyFOG()
 * 
 * Jenkins 构建完成后，将构建数据打包 POST 给 FOG Gateway。
 * FOG 作为 Bitable + 飞书的唯一写入源，统一处理所有更新。
 * 
 * 使用方式：
 *   post {
 *       always {
 *           notifyFOG()
 *       }
 *   }
 * 
 * 架构：Jenkins → POST /webhook/jenkins → FOG统一处理
 * 不再由 Jenkins 直接调飞书API或BitableAPI。
 */

def call(Map config = [:]) {
    def result = currentBuild.currentResult ?: 'UNKNOWN'
    def jobName = env.JOB_NAME ?: ''
    def buildNumberStr = env.BUILD_NUMBER ?: '0'
    def buildNumber = buildNumberStr.isInteger() ? buildNumberStr.toInteger() : 0
    def durationMs = currentBuild.duration ?: 0
    
    // FOG Gateway 地址（内网）
    def fogUrl = env.FOG_GATEWAY_URL ?: 'http://x.x.x.x:8000/webhook/jenkins' [已脱敏]
    
    // SCM 信息
    def branch = env.GIT_BRANCH ?: env.BRANCH_NAME ?: ''
    def commit = env.GIT_COMMIT ?: env.GIT_COMMIT_SHORT ?: ''
    def gitBranchUrl = env.GIT_BRANCH_URL ?: ''
    def projectPath = env.GITLAB_PROJECT_PATH ?: ''
    def gitlabUsername = env.GITLAB_USER_LOGIN ?: ''
    
    // 如果没有 projectPath，从 GIT_URL 推断
    if (!projectPath) {
        def gitUrl = env.GIT_URL ?: ''
        if (gitUrl) {
            // https://gitlab.example.com/group/project.git → group/project [已脱敏]
            projectPath = gitUrl
                .replace('https://gitlab.example.com/', '') [已脱敏]
                .replace('git@gitlab.example.com:', '') [已脱敏]
                .replace('.git', '')
        }
    }
    
    // 如果仍然没有 projectPath，从 jobName 推断（假设 jobName = 仓库名）
    if (!projectPath && jobName) {
        // 尝试常见分组路径
        def possiblePaths = [
            "android/android--2024/${jobName}",
            "backend/backend-2024/${jobName}",
            "frontend/frontend-2024/${jobName}"
        ]
        // 这里简化处理，实际应该根据配置或查询 GitLab API
        // 暂时使用第一个猜测
        projectPath = "android/android--2024/${jobName}"
    }
    
    // 如果没有 gitBranchUrl，构建一个
    if (!gitBranchUrl && projectPath && branch) {
        gitBranchUrl = "https://gitlab.example.com/${projectPath}/-/tree/${branch}" [已脱敏]
    }
    
    // Stage 结果（如果有的话）
    def stages = []
    try {
        // 从 Jenkins Pipeline 获取 stage 信息
        def stageResults = currentBuild.rawBuild?.getExecutor()?.getCurrentExecutable()?.getExecution()?.getStages()
        if (stageResults) {
            for (stage in stageResults) {
                stages.add([
                    name: stage.getName(),
                    status: stage.getStatus()?.toString() ?: 'UNKNOWN'
                ])
            }
        }
    } catch (Exception e) {
        // 非关键，拿不到就跳过
        echo "[FOG] 获取 stage 信息失败: ${e.getMessage()}"
    }
    
    // GitLab 链接（公网可访问）
    def gitlabCommitUrl = ''
    if (projectPath && commit) {
        gitlabCommitUrl = "https://gitlab.example.com/${projectPath}/-/commit/${commit}" [已脱敏]
    } else if (projectPath && branch) {
        gitlabCommitUrl = "https://gitlab.example.com/${projectPath}/-/commits/${branch}" [已脱敏]
    }
    
    // 备用：Jenkins 控制台日志（内网）
    def consoleLogUrl = "${env.BUILD_URL}console" ?: ''
    
    // 使用 JsonBuilder 安全构造 JSON payload（避免字符串拼接导致的注入/转义问题）
    def payloadMap = [
        job_name: jobName,
        build_number: buildNumber,
        status: result,
        duration_ms: durationMs,
        project_path: projectPath,
        project_id: env.GITLAB_PROJECT_ID ?: '0',
        gitlab_username: gitlabUsername,
        scm_info: [
            branch: branch,
            commit: commit,
            git_branch_url: gitBranchUrl,
            gitlab_commit_url: gitlabCommitUrl  // 新增：GitLab 提交链接
        ],
        stages: stages,
        console_log_url: consoleLogUrl,  // 备用：Jenkins 内网链接
        gitlab_commit_url: gitlabCommitUrl  // 主要：GitLab 公网链接
    ]
    
    def payload = groovy.json.JsonOutput.toJson(payloadMap)
    
    echo "[FOG] 发送构建结果到 FOG Gateway: ${fogUrl}"
    echo "[FOG] ${jobName}#${buildNumber} status=${result} branch=${branch}"
    
    // 获取 Webhook Token
    def webhookToken = env.FOG_WEBHOOK_SECRET ?: ''
    
    // POST 给 FOG Gateway，带重试
    def maxRetries = 3
    def retryCount = 0
    def success = false
    
    while (retryCount < maxRetries && !success) {
        try {
            def curlCmd = """
                curl -s -o /dev/null -w '%{http_code}' -X POST '${fogUrl}' \
                -H 'Content-Type: application/json' \
                -d '${payload.replace("'", "'\"'\"'")}'
            """
            
            // 如果有 Token，添加 Header
            if (webhookToken) {
                curlCmd = """
                    curl -s -o /dev/null -w '%{http_code}' -X POST '${fogUrl}' \
                    -H 'Content-Type: application/json' \
                    -H 'X-Gitlab-Token: ${webhookToken}' \
                    -d '${payload.replace("'", "'\"'\"'")}'
                """
            }
            
            def httpCode = sh(
                script: curlCmd,
                returnStdout: true
            ).trim().toInteger()
            
            if (httpCode in [200, 201, 202]) {
                echo "[FOG] ✅ 通知成功 (HTTP ${httpCode})"
                success = true
            } else {
                echo "[FOG] ⚠️ 非预期响应 (HTTP ${httpCode})，重试 ${retryCount + 1}/${maxRetries}"
                retryCount++
            }
        } catch (Exception e) {
            echo "[FOG] ❌ 发送失败: ${e.getMessage()}，重试 ${retryCount + 1}/${maxRetries}"
            retryCount++
        }
        
        if (!success && retryCount < maxRetries) {
            sleep(2 * retryCount)  // 指数退避: 2s, 4s
        }
    }
    
    if (!success) {
        echo "[FOG] ❌ 通知FOG失败（已重试${maxRetries}次），构建数据将不会被FOG处理"
    }
}
