#!/usr/bin/env groovy

/**
 * runApifoxTests - 执行 Apifox 接口测试
 *
 * 功能：通过动态 Docker 容器运行 Apifox CLI，执行接口自动化测试。
 *
 * 调用方式：
 *   withCredentials([string(credentialsId: 'apifox-token', variable: 'APIFOX_ACCESS_TOKEN')]) {
 *       runApifoxTests(
 *           projectId: '项目ID',
 *           environment: 'test',
 *           testCasePath: '测试套件名称'
 *       )
 *   }
 *
 * 参数说明：
 *   - projectId:    Apifox 项目 ID（优先使用参数【在该项目的 Jenkinsfile 里声明好对应的 Apifox ID】，否则读取 env.APIFOX_PROJECT_ID）
 *   - environment:  apifox环境名称，默认 '测试环境'
 *   - testCasePath: 指定测试套件，为空则执行全部用例
 *   - timeout:      超时时间（秒），默认 300
 *   - failOnError:  测试失败时是否中断构建，默认 false（标记 UNSTABLE）
 *   - outputFile:   JUnit 报告文件名，默认 'apifox-result.xml'
 *   - reportDir:    报告存放目录，默认 'apifox-report'
 *   - dockerImage:  使用的 Docker 镜像，默认 'node:22-alpine'
 *
 * 前置条件：
 *   1. Jenkins Agent 已安装 Docker
 *   2. Jenkins 已安装 Docker Pipeline 插件
 *   3. Jenkins 容器已挂载宿主机的 Docker Socket
 *   4. 已通过 withCredentials 注入 APIFOX_ACCESS_TOKEN
 */

def call(Map config = [:]) {
    // 参数解析：参数优先级高于环境变量，环境变量优先级高于默认值
    def projectId = config.projectId ?: env.APIFOX_PROJECT_ID ?: ''
    def accessToken = env.APIFOX_ACCESS_TOKEN ?: ''
    def environment = config.environment ?: env.APIFOX_ENVIRONMENT ?: '测试环境'
    def testCasePath = config.testCasePath ?: env.APIFOX_TEST_CASE_PATH ?: ''
    def timeout = config.timeout ?: 300
    def failOnError = config.failOnError != null ? config.failOnError : false
    def outputFile = config.outputFile ?: 'apifox-result.xml'
    def reportDir = config.reportDir ?: 'apifox-report'
    def dockerImage = config.dockerImage ?: 'node:22-alpine'

    if (!accessToken) {
        def msg = 'Apifox Access Token 未配置。请使用 withCredentials 注入，Credentials ID 建议为 apifox-token。'
        handleError(msg, failOnError)
        return
    }

    if (!projectId) {
        def msg = 'Apifox Project ID 未配置。请通过 projectId 参数或 env.APIFOX_PROJECT_ID 环境变量指定。'
        handleError(msg, failOnError)
        return
    }

    // 检查 Docker 是否可用
    def dockerAvailable = sh(script: 'which docker 2>/dev/null || echo "NOT_FOUND"', returnStdout: true).trim()
    if (dockerAvailable == 'NOT_FOUND') {
        handleError('当前 Jenkins Agent 未安装 Docker，无法使用动态容器方案。', failOnError)
        return
    }

    echo "[Apifox] 镜像=${dockerImage} 项目=${projectId} 环境=${environment} 测试套件=${testCasePath ?: '（全部）'}"

    sh "mkdir -p ${reportDir}"

    def testSuccess = true
    def hasFailures = false

    try {
        // 启动动态容器：使用 node:22-alpine 镜像，覆盖 entrypoint 防止默认执行 node
        docker.image(dockerImage).inside("--entrypoint=''") {
            // 在容器内安装 Apifox CLI
            sh '''
                npm config set registry https://registry.npmmirror.com
                npm install -g @apifox/cli --silent
            '''

            // 构建 apifox run 命令参数
            def cmdParts = ['apifox run']
            cmdParts << "--project ${projectId}"
            cmdParts << "--environment ${environment}"
            if (testCasePath) {
                cmdParts << "--test-case \"${testCasePath}\""
            }
            cmdParts << "--output-junit ${outputFile}"
            cmdParts << "--timeout ${timeout}"

            def cmd = cmdParts.join(' ')

            // 执行测试：set +x 关闭命令回显，防止 Token 泄露
            sh """
                set +x
                ${cmd} --access-token "\${APIFOX_ACCESS_TOKEN}"
            """

            // 修复文件权限：容器默认以 root 运行，需放开权限让宿主机 Jenkins 读取
            sh "chmod -R a+rwx ${WORKSPACE}/${reportDir} 2>/dev/null || true"
            sh "chmod a+rw ${WORKSPACE}/${outputFile} 2>/dev/null || true"
        }
    } catch (Exception e) {
        echo "[Apifox] 测试执行异常: ${e.getMessage()}"
        testSuccess = false
    }

    sh "mv ${outputFile} ${reportDir}/ 2>/dev/null || true"

    // 解析 JUnit 报告
    def junitFile = "${reportDir}/${outputFile}"
    if (fileExists(junitFile)) {
        try {
            junit testResults: junitFile, allowEmptyResults: true
            def content = readFile(file: junitFile)

            // 解析 JUnit 报告（使用显式 Matcher API，避免 Groovy CPS 隐式行为差异）
            def failures = 0
            def errors = 0
            try {
                def fm = content =~ /failures=["'](\d+)["']/
                if (fm.find()) {
                    failures = fm.group(1).toInteger()
                }
                def em = content =~ /errors=["'](\d+)["']/
                if (em.find()) {
                    errors = em.group(1).toInteger()
                }
            } catch (Exception e) {
                echo "[Apifox] JUnit 正则解析异常: ${e.getMessage()}"
            }

            if (failures > 0 || errors > 0) {
                echo "[Apifox] 测试存在失败: failures=${failures} errors=${errors}"
                hasFailures = true
            }
        } catch (Exception e) {
            echo "[Apifox] JUnit 报告解析异常: ${e.getMessage()}"
        }
    } else {
        echo "[Apifox] 未找到 JUnit 报告: ${junitFile}"
        hasFailures = true
    }

    // 归档报告到 Jenkins 构建记录
    archiveArtifacts artifacts: "${reportDir}/**/*", allowEmptyArchive: true

    // 根据测试结果标记构建状态
    if (!testSuccess || hasFailures) {
        if (failOnError) {
            error 'Apifox 接口测试失败'
        } else {
            currentBuild.result = 'UNSTABLE'
        }
    }
}

/**
 * 统一错误处理：根据 failOnError 决定是中断构建还是标记 UNSTABLE
 */
def handleError(String msg, boolean fail) {
    if (fail) {
        error msg
    } else {
        echo "[Apifox] ${msg}"
        currentBuild.result = 'UNSTABLE'
    }
}
