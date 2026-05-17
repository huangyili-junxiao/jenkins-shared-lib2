#!/usr/bin/env groovy

/**
 * FOG v3.1 — fogPipeline()
 *
 * 使用方式：
 *   @Library('fog-shared-lib') _
 *   fogPipeline()
 *
 *   // 带项目配置：
 *   fogPipeline(apifoxProjectId: '12345')
 *
 * 功能：
 *   - 自动推断 Git 分支 URL
 *   - 灵活测试开关：根据触发类型智能选择测试组合
 *   - 手动构建时提供参数面板（复选框），可自由勾选
 *   - 支持项目级 pipeline-config.json 覆盖默认规则
 *   - 零配置向后兼容，新项目只需一行
 *
 * 触发 → 测试映射：
 *   Push feature分支 → 单元 + SonarQube
 *   Push main/develop → 单元 + Apifox + SonarQube
 *   MR 发起           → 单元 + Apifox + SonarQube
 *   定时任务           → 单元 + Apifox + JMeter + SonarQube
 *   手动触发           → 按用户勾选
 */

def call(Map config = [:]) {
    // ============================================================
    // 1. 辅助函数（闭包）
    // ============================================================

    /**
     * 检测当前构建的触发类型。
     * 优先级：GitLab 插件变量 > getBuildCauses() > 分支名启发式
     * 返回: 'push' | 'mr' | 'timer' | 'manual' | 'branch_indexing' | 'unknown'
     *
     * 注意：GitLab Webhook 触发的构建在 getBuildCauses() 中可能显示为
     * 泛型 UserIdCause 而非 SCMTrigger，所以必须先检测 GitLab 专属环境变量。
     *
     * getBuildCauses() 返回的 Cause 对象经 Pipeline 层序列化后，
     * _class 是官方暴露的合法键，记录完整的 Java 类全限定名。
     */
    def detectTriggerType = {
        // 第一优先级：GitLab 插件注入的环境变量（最精确）
        if (env.gitlabMergeRequestIid?.trim()) {
            return 'mr'
        }
        if (env.gitlabActionType == 'PUSH') {
            return 'push'
        }

        // 第二优先级：Jenkins 原生 Cause 对象，精确全类名匹配避免误判
        try {
            def causes = currentBuild.getBuildCauses()
            for (cause in causes) {
                def cls = cause._class ?: ''
                if (cls == 'hudson.triggers.TimerTrigger$TimerTriggerCause')    return 'timer'
                if (cls == 'jenkins.branch.BranchIndexingCause')                return 'branch_indexing'
                if (cls == 'hudson.model.Cause$UserIdCause')                    return 'manual'
                if (cls == 'hudson.triggers.SCMTrigger$SCMTriggerCause')        return 'push'
                if (cls == 'hudson.model.Cause$UpstreamCause')                  return 'upstream'
            }
        } catch (Exception e) {
            echo "[trigger] getBuildCauses() 不可用: ${e.getMessage()}"
        }

        // 第三优先级：分支名启发式（多分支 Pipeline 兜底）
        def branchName = env.GIT_BRANCH ?: env.BRANCH_NAME ?: ''
        if (branchName.startsWith('MR-') || branchName.startsWith('PR-')) {
            return 'mr'
        }

        return 'unknown'
    }

    /**
     * 加载项目级测试配置。
     * 来源（优先级从高到低）：
     *   1. call() 的 Map 参数（Jenkinsfile 里传给 fogPipeline() 的）
     *   2. 仓库根目录 pipeline-config.json
     *   3. Jenkins 环境变量
     *   4. 硬编码默认值
     */
    def loadProjectConfig = { Map callConfig ->
        def cfg = [
            apifoxProjectId: callConfig.apifoxProjectId ?: '',
            apifoxEnabled:   callConfig.apifoxEnabled != null ? callConfig.apifoxEnabled : true,
            jmeterEnabled:   callConfig.jmeterEnabled != null ? callConfig.jmeterEnabled : true,
            triggerOverrides: [:]
        ]

        // 尝试读取仓库中的 pipeline-config.json
        try {
            if (fileExists('pipeline-config.json')) {
                def fileCfg = readJSON file: 'pipeline-config.json'
                echo "[config] 已加载 pipeline-config.json"

                def tests = fileCfg.tests ?: [:]
                if (tests.apifox instanceof Map) {
                    cfg.apifoxProjectId = cfg.apifoxProjectId ?: (tests.apifox.project_id ?: '')
                    cfg.apifoxEnabled = tests.apifox.enabled != false
                }
                if (tests.jmeter instanceof Map) {
                    cfg.jmeterEnabled = tests.jmeter.enabled != false
                }

                if (fileCfg.triggers instanceof Map) {
                    cfg.triggerOverrides = fileCfg.triggers
                }
            }
        } catch (Exception e) {
            echo "[config] WARNING: pipeline-config.json 解析失败（JSON 格式可能有误），回退到默认配置"
            echo "[config] 错误详情: ${e.getMessage()}"
        }

        // 环境变量兜底
        if (!cfg.apifoxProjectId && env.APIFOX_PROJECT_ID?.trim()) {
            cfg.apifoxProjectId = env.APIFOX_PROJECT_ID.trim()
        }

        return cfg
    }

    /**
     * 综合决策：本次构建应该跑哪些测试。
     *
     * 优先级链条：
     *   手动触发 → 用户勾选（params）优先
     *   自动触发 → pipeline-config.json 覆盖 > 触发器默认查表
     */
    def computeTestSelection = { Map projectCfg ->
        def trigger = detectTriggerType()
        def branchName = env.GIT_BRANCH ?: env.BRANCH_NAME ?: ''
        def isMainBranch = branchName in ['develop', 'main', 'master', 'release']

        // ---- 触发器默认查表 ----
        def defaults = [
            push:            [unit: true,  apifox: isMainBranch, jmeter: false, sonar: true],
            mr:              [unit: true,  apifox: true,         jmeter: false, sonar: true],
            timer:           [unit: true,  apifox: true,         jmeter: true,  sonar: true],
            manual:          [unit: true,  apifox: false,        jmeter: false, sonar: true],
            upstream:        [unit: true,  apifox: false,        jmeter: false, sonar: true],
            branch_indexing: [unit: false, apifox: false,        jmeter: false, sonar: false],
            unknown:         [unit: true,  apifox: false,        jmeter: false, sonar: true]
        ]

        def base = defaults[trigger] ?: defaults['unknown']

        // ---- pipeline-config.json 覆盖触发器默认 ----
        def triggerOverrides = projectCfg.triggerOverrides ?: [:]
        def triggerCfg = triggerOverrides[trigger] ?: [:]

        def runUnit   = triggerCfg.containsKey('unit')   ? triggerCfg.unit   : base.unit
        def runApifox = triggerCfg.containsKey('apifox') ? triggerCfg.apifox : base.apifox
        def runJmeter = triggerCfg.containsKey('jmeter') ? triggerCfg.jmeter : base.jmeter
        def runSonar  = triggerCfg.containsKey('sonar')  ? triggerCfg.sonar  : base.sonar

        // ---- 手动触发：用户勾选覆盖一切 ----
        if (trigger == 'manual') {
            try {
                if (params.RUN_UNIT_TESTS != null)     runUnit   = params.RUN_UNIT_TESTS
                if (params.RUN_APIFOX_TESTS != null)   runApifox = params.RUN_APIFOX_TESTS
                if (params.RUN_JMETER_TESTS != null)   runJmeter = params.RUN_JMETER_TESTS
                if (params.RUN_SONAR_SCAN != null)     runSonar  = params.RUN_SONAR_SCAN
            } catch (Exception e) {
                // params 不可用时保持触发器默认值
            }
        }

        // ---- Apifox/JMeter 全局开关 ----
        if (!projectCfg.apifoxEnabled) runApifox = false
        if (!projectCfg.jmeterEnabled) runJmeter = false

        // 没有配置 Apifox 项目 ID → 无法跑接口测试，强制关闭
        if (!projectCfg.apifoxProjectId) {
            if (runApifox) {
                echo '[决策] Apifox 未配置项目 ID，自动跳过（当前触发器要求跑但没有配置 ID，请检查是否遗漏了 apifoxProjectId 参数）'
            }
            runApifox = false
        }

        echo "=== FOG v3.1 测试决策 ==="
        echo "触发类型: ${trigger}  分支: ${branchName}  主分支: ${isMainBranch}"
        echo "单元测试: ${runUnit}  Apifox: ${runApifox}  JMeter: ${runJmeter}  SonarQube: ${runSonar}"

        return [
            trigger:    trigger,
            runUnit:    runUnit,
            runApifox:  runApifox,
            runJmeter:  runJmeter,
            runSonar:   runSonar,
            apifoxPid:  projectCfg.apifoxProjectId ?: ''
        ]
    }

    // ============================================================
    // 2. 声明式流水线
    // ============================================================

    pipeline {
        agent any

        parameters {
            booleanParam(name: 'RUN_UNIT_TESTS',   defaultValue: true,  description: '执行单元测试（含覆盖率红线检查）')
            booleanParam(name: 'RUN_APIFOX_TESTS', defaultValue: false, description: '执行 Apifox 接口自动化测试（需 Jenkins 已配置 apifox-token 凭据）')
            booleanParam(name: 'RUN_JMETER_TESTS', defaultValue: false, description: '执行 JMeter 压力测试（耗时较长，需仓库含 .jmx 文件）')
            booleanParam(name: 'RUN_SONAR_SCAN',   defaultValue: true,  description: '执行 SonarQube 代码质量扫描')
            string(name: 'APIFOX_PROJECT_ID',      defaultValue: '',    description: 'Apifox 项目 ID（可选，也可通过 pipeline-config.json 或 Jenkinsfile 参数传入）')
        }

        stages {
            stage('检出代码') {
                steps {
                    checkout scm
                    script {
                        // === Git 信息推断（必须在 checkout scm 之后） ===
                        def _gitUrl = sh(script: 'git remote get-url origin 2>/dev/null || echo ""', returnStdout: true).trim()
                        def _branch = sh(script: 'git rev-parse --abbrev-ref HEAD', returnStdout: true).trim()
                        def _cleanUrl = _gitUrl
                            .replace('git@gitlab.example.com:', 'https://gitlab.example.com/') [已脱敏]
                            .replace('.git', '')
                        def _branchUrl = "${_cleanUrl}/-/tree/${_branch}"
                        def _homeUrl = _cleanUrl

                        env.GIT_BRANCH = _branch
                        env.GIT_COMMIT_SHORT = sh(script: 'git rev-parse --short HEAD', returnStdout: true).trim()
                        env.GIT_BRANCH_URL = _branchUrl
                        env.PROJECT_HOME_URL = _homeUrl

                        // === 触发检测 + 配置加载 + 决策 → 写入 env 供后续 when 条件读取 ===
                        def projectCfg = loadProjectConfig(config)
                        def sel = computeTestSelection(projectCfg)

                        env._TRIGGER     = sel.trigger
                        env._RUN_UNIT    = sel.runUnit   ? '1' : '0'
                        env._RUN_APIFOX  = sel.runApifox ? '1' : '0'
                        env._RUN_JMETER  = sel.runJmeter ? '1' : '0'
                        env._RUN_SONAR   = sel.runSonar  ? '1' : '0'
                        env._APIFOX_PID  = sel.apifoxPid ?: params.APIFOX_PROJECT_ID ?: ''
                    }
                }
            }

            stage('编译构建') {
                when { expression { env._RUN_UNIT == '1' } }
                steps {
                    script {
                        if (fileExists('pom.xml')) {
                            echo 'Maven 项目'
                            sh 'mvn clean compile -DskipTests'
                        } else if (fileExists('build.gradle') || fileExists('build.gradle.kts')) {
                            echo 'Gradle 项目'
                            if (fileExists('gradlew')) {
                                sh './gradlew build -x test'
                            } else {
                                echo '警告: 有 build.gradle 但缺少 gradlew (Gradle Wrapper)，跳过编译'
                                echo '提示: 运行 "gradle wrapper" 或 "./gradlew wrapper" 生成 wrapper 文件'
                            }
                        } else if (fileExists('package.json')) {
                            echo '前端项目'
                            sh 'npm ci && npm run build'
                        } else if (fileExists('requirements.txt') || fileExists('pyproject.toml')) {
                            echo 'Python 项目'
                            sh 'pip install -r requirements.txt'
                        } else {
                            echo '未识别技术栈，跳过编译'
                        }
                    }
                }
            }

            stage('单元测试') {
                when { expression { env._RUN_UNIT == '1' } }
                steps {
                    runTestsWithCoverage()
                }
            }

            stage('Apifox 接口测试') {
                when { expression { env._RUN_APIFOX == '1' } }
                steps {
                    script {
                        def apifoxPid = env._APIFOX_PID ?: ''
                        if (!apifoxPid) {
                            echo '[Apifox] 跳过：未配置 APIFOX_PROJECT_ID'
                            echo '[Apifox] 请在以下任一位置配置：'
                            echo '  1. Jenkinsfile: fogPipeline(apifoxProjectId: "xxx")'
                            echo '  2. pipeline-config.json: {"tests":{"apifox":{"project_id":"xxx"}}}'
                            echo '  3. Jenkins 环境变量: APIFOX_PROJECT_ID'
                            currentBuild.result = 'UNSTABLE'
                            return
                        }

                        try {
                            withCredentials([string(credentialsId: 'apifox-token', variable: 'APIFOX_ACCESS_TOKEN')]) {
                                runApifoxTests(projectId: apifoxPid, failOnError: false)
                            }
                        } catch (Exception e) {
                            echo "[Apifox] 凭据 'apifox-token' 未在 Jenkins 中配置: ${e.getMessage()}"
                            echo '[Apifox] 请在 Jenkins → Manage Jenkins → Credentials → 添加 Secret text 凭据，ID 设为 apifox-token'
                            currentBuild.result = 'UNSTABLE'
                        }
                    }
                }
            }

            stage('JMeter 压力测试') {
                when { expression { env._RUN_JMETER == '1' } }
                steps {
                    script {
                        if (!fileExists('tests/performance/test-plan.jmx')) {
                            echo '[JMeter] 跳过：未找到 tests/performance/test-plan.jmx'
                            echo '[JMeter] 请在 Apifox → 自动化测试 → 导出 → JMeter(.jmx) → 保存到仓库 tests/performance/ 目录'
                            return
                        }
                        runJMeterTests(failOnError: false)
                    }
                }
            }

            stage('SonarQube 扫描') {
                when { expression { env._RUN_SONAR == '1' } }
                steps {
                    sonarScan(env.JOB_NAME)
                }
            }
        }

        post {
            always {
                // FOG v3.0 单通道架构：Jenkins只POST给FOG，FOG统一处理Bitable+飞书
                // 废除 notifyFeishu() 直连路径，FOG是Bitable唯一写入口
                notifyFOG()
            }
        }
    }
}
