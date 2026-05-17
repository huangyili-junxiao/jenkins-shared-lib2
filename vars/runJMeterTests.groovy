#!/usr/bin/env groovy

/**
 * runJMeterTests - 执行 JMeter 压力测试
 *
 * 功能：通过动态 Docker 容器运行 Apache JMeter，执行性能/压力测试。
 *
 * 调用方式：
 *   // 最简调用（全部从 jmeter.config.json 读取）
 *   runJMeterTests()
 *
 *   // 带参数覆盖
 *   runJMeterTests(
 *       threadCount: 1600,
 *       duration: 600,
 *       maxErrorRate: 5.0,
 *       maxAvgResponseTimeMs: 2000
 *   )
 *
 * 参数说明：
 *   - jmxFile:               JMeter 测试计划路径，默认 'tests/performance/test-plan.jmx'
 *   - threadCount:            并发线程数，默认 100
 *   - rampUp:                 启动时间（秒），默认 60
 *   - duration:               持续时间（秒），默认 300
 *   - maxErrorRate:           最大错误率（%），默认 5.0
 *   - maxAvgResponseTimeMs:   最大平均响应时间（ms），默认 2000
 *   - maxP90ResponseTimeMs:   最大 P90 响应时间（ms），默认 3000
 *   - failOnError:            测试失败时是否中断构建，默认 false（标记 UNSTABLE）
 *   - reportDir:              报告存放目录，默认 'jmeter-report'
 *   - dockerImage:            使用的 Docker 镜像，默认 'justb4/jmeter:latest'
 *   - jmeterOptions:          额外的 JMeter 命令行选项，默认 ''
 *
 * 前置条件：
 *   1. Jenkins Agent 已安装 Docker
 *   2. Jenkins 已安装 Docker Pipeline 插件
 *   3. Jenkins 容器已挂载宿主机的 Docker Socket
 *   4. 项目仓库中存在 .jmx 文件（可从 Apifox → 导出 → JMeter(.jmx) 一键生成）
 *   5. 可选：项目根目录有 jmeter.config.json
 *
 * jmeter.config.json 示例（仓库根目录）：
 *   {
 *     "thread_count": 1600,
 *     "ramp_up_seconds": 60,
 *     "duration_seconds": 300,
 *     "max_error_rate": 5.0,
 *     "max_avg_response_time_ms": 2000,
 *     "max_p90_response_time_ms": 3000
 *   }
 *
 * .jmx 参数化说明：
 *   要让 -J 参数动态覆盖并发数等值，.jmx 中 Thread Group 需使用函数占位符：
 *     Number of Threads:  ${__P(threadCount, 100)}
 *     Ramp-Up Period:     ${__P(rampUp, 60)}
 *     Duration:           ${__P(duration, 300)}
 *   如未参数化，脚本会在执行前自动用 sed 替换 .jmx 中的硬编码值。
 */

def call(Map config = [:]) {
    // ============================================================
    // 参数解析：调用传入 > jmeter.config.json > 环境变量 > 默认值
    // ============================================================

    // 读取项目级配置（如果存在）
    def projectConfig = [:]
    if (fileExists('jmeter.config.json')) {
        projectConfig = readJSON file: 'jmeter.config.json'
        echo "[JMeter] 已读取项目配置 jmeter.config.json"
    }

    // 合并参数：调用传入 > 项目配置 > 环境变量 > 默认值
    def jmxFile              = config.jmxFile              ?: 'tests/performance/test-plan.jmx'
    def threadCount          = config.threadCount          ?: projectConfig.thread_count          ?: 100
    def rampUp               = config.rampUp               ?: projectConfig.ramp_up_seconds       ?: 60
    def duration             = config.duration             ?: projectConfig.duration_seconds      ?: 300
    def maxErrorRate         = config.maxErrorRate         ?: projectConfig.max_error_rate        ?: 5.0
    def maxAvgResponseTimeMs = config.maxAvgResponseTimeMs ?: projectConfig.max_avg_response_time_ms ?: 2000
    def maxP90ResponseTimeMs = config.maxP90ResponseTimeMs ?: projectConfig.max_p90_response_time_ms ?: 3000
    def failOnError          = config.failOnError != null  ? config.failOnError : false
    def reportDir            = config.reportDir            ?: 'jmeter-report'
    def dockerImage          = config.dockerImage          ?: 'justb4/jmeter:latest'
    def jmeterOptions        = config.jmeterOptions        ?: ''

    // ============================================================
    // 前置检查
    // ============================================================

    if (!fileExists(jmxFile)) {
        def msg = """
        JMeter 测试计划未找到: ${jmxFile}
        请执行以下任一操作后提交到仓库：
        1. 在 Apifox 中 → 自动化测试 → ... → 导出 → JMeter(.jmx) → 保存到 ${jmxFile}
        2. 手动编写 JMeter 测试计划并保存到 ${jmxFile}
        """
        handleError(msg, failOnError)
        return
    }

    def dockerAvailable = sh(script: 'which docker 2>/dev/null || echo "NOT_FOUND"', returnStdout: true).trim()
    if (dockerAvailable == 'NOT_FOUND') {
        handleError('当前 Jenkins Agent 未安装 Docker，无法使用动态容器方案执行 JMeter。', failOnError)
        return
    }

    // ============================================================
    // 执行 JMeter
    // ============================================================

    echo "[JMeter] 镜像=${dockerImage}"
    echo "[JMeter] 测试计划=${jmxFile}  并发线程=${threadCount}  启动时间=${rampUp}s  持续时间=${duration}s"
    echo "[JMeter] 阈值: 错误率<${maxErrorRate}%  平均响应<${maxAvgResponseTimeMs}ms  P90<${maxP90ResponseTimeMs}ms"

    sh "mkdir -p ${reportDir}"

    def testSuccess = true
    def errorRate = 0.0
    def avgResponseTime = 0.0
    def p90ResponseTime = 0.0

    try {
        // 按线程数自动缩放 JVM 堆（每线程 2MB，最少 1GB，避免高并发 OOM）
        def jvmHeapMB = Math.max(1024, (threadCount * 2) as int)
        def containerEnv = "--entrypoint='' -e JVM_ARGS=-Xms${(jvmHeapMB / 2) as int}m -Xmx${jvmHeapMB}m"

        docker.image(dockerImage).inside(containerEnv) {
            // 修补 Apifox 导出的 .jmx：确保压测参数与配置一致
            // JMeter 的 -J 参数只能覆盖使用了 ${__P(...)} 函数占位符的值，
            // 如果 .jmx 是硬编码数值（Apifox 导出默认如此），-J 无效。
            // 此处用 sed 直接修改 .jmx XML，作为兜底保证。
            //
            // 注意：LoopController.loops 必须设为 -1（无限循环），否则 Duration 参数会被忽略。
            // Apifox 导出的 .jmx 通常 loops=1，会导致只跑一轮就结束。
            sh """
                JMX_FILE="${jmxFile}"

                # 并发线程数: <stringProp name="ThreadGroup.num_threads">100</stringProp>
                sed -i 's|name="ThreadGroup\\.num_threads">[0-9]*<|name="ThreadGroup.num_threads">${threadCount}<|g' "\$JMX_FILE"

                # 启动时间（秒，支持小数如 30.5）: <stringProp name="ThreadGroup.ramp_time">60</stringProp>
                sed -i 's|name="ThreadGroup\\.ramp_time">[0-9.]*<|name="ThreadGroup.ramp_time">${rampUp}<|g' "\$JMX_FILE"

                # 持续时间（秒）: <stringProp name="ThreadGroup.duration">300</stringProp>
                sed -i 's|name="ThreadGroup\\.duration">[0-9]*<|name="ThreadGroup.duration">${duration}<|g' "\$JMX_FILE"

                # 出错后继续（不中断线程组）: <stringProp name="ThreadGroup.on_sample_error">continue</stringProp>
                sed -i 's|name="ThreadGroup\\.on_sample_error">[^<]*<|name="ThreadGroup.on_sample_error">continue<|g' "\$JMX_FILE"

                # 循环次数 = -1（无限循环，配合 Duration 使用）
                # 兼容三种 JMX 标签写法: stringProp / intProp / longProp
                sed -i 's|name="LoopController\\.loops">[^<]*<|name="LoopController.loops">-1<|g' "\$JMX_FILE"
            """

            // 验证容器内 JMeter 可用
            sh 'jmeter --version 2>&1 | head -3'

            // 执行 JMeter 非 GUI 模式
            // -n : 非 GUI 模式
            // -t : 指定测试计划
            // -l : 输出 JTL 结果文件
            // -e : 测试结束后生成 HTML Dashboard
            // -o : Dashboard 输出目录（必须为空或不存在）
            // -j : JMeter 自身运行日志
            sh """
                rm -rf ${reportDir}/dashboard ${reportDir}/result.jtl

                jmeter -n \
                    -t "${jmxFile}" \
                    -JthreadCount=${threadCount} \
                    -JrampUp=${rampUp} \
                    -Jduration=${duration} \
                    -l ${reportDir}/result.jtl \
                    -e -o ${reportDir}/dashboard \
                    -j ${reportDir}/jmeter.log \
                    ${jmeterOptions}
            """

            // 修复文件权限：容器以 root 运行，放开权限让宿主机 Jenkins 读取
            sh "chmod -R a+rwx ${WORKSPACE}/${reportDir} 2>/dev/null || true"
        }
    } catch (Exception e) {
        echo "[JMeter] 测试执行异常: ${e.getMessage()}"
        testSuccess = false
    }

    // ============================================================
    // 结果解析：从 Dashboard 的 statistics.json 提取指标
    // ============================================================

    def statsFile = "${reportDir}/dashboard/statistics.json"
    if (fileExists(statsFile)) {
        try {
            def stats = readJSON file: statsFile
            def total = stats.Total ?: [:]

            def sampleCount = (total.sampleCount ?: 0).toDouble()
            def errorCount   = (total.errorCount ?: 0).toDouble()
            errorRate        = (total.errorPct ?: 0).toDouble()      // JMeter 已算好百分比
            avgResponseTime  = (total.meanResTime ?: 0).toDouble()
            p90ResponseTime  = (total.pct1ResTime ?: 0).toDouble()   // pct1 = 90th percentile

            echo "[JMeter] ========== 测试结果摘要 =========="
            echo "[JMeter] 总请求数:     ${sampleCount as int}"
            echo "[JMeter] 错误数:       ${errorCount as int}"
            echo "[JMeter] 错误率:       ${errorRate.round(2)}%  (阈值 < ${maxErrorRate}%)"
            echo "[JMeter] 平均响应时间: ${Math.round(avgResponseTime)}ms  (阈值 < ${maxAvgResponseTimeMs}ms)"
            echo "[JMeter] P90 响应时间:  ${Math.round(p90ResponseTime)}ms  (阈值 < ${maxP90ResponseTimeMs}ms)"
            echo "[JMeter] ======================================="

            if (errorRate > maxErrorRate) {
                echo "[JMeter] FAIL: 错误率 ${errorRate.round(2)}% 超过阈值 ${maxErrorRate}%"
                testSuccess = false
            }
            if (avgResponseTime > maxAvgResponseTimeMs) {
                echo "[JMeter] FAIL: 平均响应时间 ${Math.round(avgResponseTime)}ms 超过阈值 ${maxAvgResponseTimeMs}ms"
                testSuccess = false
            }
            if (p90ResponseTime > maxP90ResponseTimeMs) {
                echo "[JMeter] FAIL: P90 响应时间 ${Math.round(p90ResponseTime)}ms 超过阈值 ${maxP90ResponseTimeMs}ms"
                testSuccess = false
            }

            if (testSuccess) {
                echo "[JMeter] PASS: 所有性能指标均在阈值范围内"
            }
        } catch (Exception e) {
            echo "[JMeter] 解析 statistics.json 异常: ${e.getMessage()}"
            testSuccess = false
        }
    } else {
        echo "[JMeter] 未找到统计数据文件: ${statsFile}（JMeter 可能未生成任何样本）"
        testSuccess = false
    }

    // ============================================================
    // 归档报告到 Jenkins 构建记录
    // ============================================================

    // 发布 HTML Dashboard 到 Jenkins（需要 HTML Publisher 插件，如无则跳过）
    try {
        publishHTML(
            target: [
                allowMissing: true,
                keepAll: true,
                reportDir: reportDir + '/dashboard',
                reportFiles: 'index.html',
                reportName: 'JMeter 压力测试报告'
            ]
        )
    } catch (Exception e) {
        echo "[JMeter] HTML Publisher 插件不可用，报告请从归档中下载: ${reportDir}/dashboard/index.html"
    }

    archiveArtifacts artifacts: "${reportDir}/**/*", allowEmptyArchive: true

    // ============================================================
    // 结果判定
    // ============================================================
    if (!testSuccess) {
        if (failOnError) {
            error 'JMeter 压力测试未通过，请查看 Dashboard 报告定位性能瓶颈。'
        } else {
            currentBuild.result = 'UNSTABLE'
            echo '[JMeter] 构建标记为 UNSTABLE，Pipeline 继续执行后续步骤。'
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
        echo "[JMeter] ${msg}"
        currentBuild.result = 'UNSTABLE'
    }
}
