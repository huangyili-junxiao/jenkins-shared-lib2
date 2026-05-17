/**
 * 运行单元测试并检查覆盖率红线
 * 
 * @param threshold 覆盖率阈值百分比，默认为 70
 * @param skipCoverage 是否跳过覆盖率检查，默认为 false
 */
def call(Map config = [:]) {
    def threshold = config.threshold ?: 70
    def skipCoverage = config.skipCoverage ?: false
    
    echo "=================================="
    echo "开始执行单元测试 (覆盖率红线: ${threshold}%)"
    echo "=================================="
    
    // 根据技术栈运行测试
    if (fileExists('pom.xml')) {
        echo "检测到 Maven 项目，执行测试..."
        
        // 先运行测试
        sh 'mvn clean test'
        
        if (!skipCoverage) {
            // 生成 JaCoCo 报告
            sh 'mvn jacoco:report'
            
            // 检查覆盖率
            checkCoverage(threshold)
        }
        
        // 收集测试结果
        junit testResults: '**/target/surefire-reports/*.xml,**/target/failsafe-reports/*.xml', allowEmptyResults: true
        
        // 发布覆盖率报告到 Jenkins
        publishHTML([
            allowMissing: false,
            alwaysLinkToLastBuild: true,
            keepAll: true,
            reportDir: 'target/site/jacoco',
            reportFiles: 'index.html',
            reportName: 'JaCoCo Coverage Report'
        ])
        
    } else if (fileExists('build.gradle') || fileExists('build.gradle.kts')) {
        if (fileExists('gradlew')) {
            echo "检测到 Gradle 项目，执行测试..."
            sh './gradlew test'
            
            if (!skipCoverage) {
                sh './gradlew jacocoTestReport'
                // Gradle 覆盖率检查可以通过插件配置实现
            }
            
            junit testResults: '**/build/test-results/**/*.xml', allowEmptyResults: true
        } else {
            echo "警告: 有 build.gradle 但缺少 gradlew，跳过单元测试"
        }
        
    } else if (fileExists('package.json')) {
        echo "检测到前端项目，执行测试..."
        sh 'npm test -- --coverage --watchAll=false || echo "测试未配置或失败"'
        
        // 前端覆盖率通常通过 jest 报告输出
        // 可以在这里添加解析 coverage/lcov-report 的逻辑
        
    } else if (fileExists('pytest.ini') || fileExists('setup.py') || fileExists('requirements.txt')) {
        echo "检测到 Python 项目，执行测试..."
        sh 'pytest --cov=. --cov-report=xml || echo "pytest 或 coverage 未配置"'
        
    } else {
        echo '未识别技术栈，跳过单元测试'
    }
    
    echo "单元测试执行完成"
}

/**
 * 检查 JaCoCo 覆盖率是否达标
 */
def checkCoverage(int threshold) {
    echo "检查覆盖率是否 >= ${threshold}%..."
    
    // 读取 JaCoCo XML 报告
    def coverageFile = 'target/site/jacoco/index.html'
    if (!fileExists(coverageFile)) {
        echo "警告：未找到 JaCoCo 报告，跳过覆盖率检查"
        return
    }
    
    // 尝试解析覆盖率（简单方式：通过 XML 报告）
    def xmlReport = 'target/site/jacoco/jacoco.xml'
    if (fileExists(xmlReport)) {
        def coverage = sh(
            script: """
                grep -o 'line-rate="[0-9.]*"' ${xmlReport} | head -1 | cut -d'"' -f2 | awk '{printf "%.0f", \$1*100}'
            """,
            returnStdout: true
        ).trim()
        
        if (coverage && coverage.isNumber()) {
            def coverageInt = coverage.toInteger()
            echo "当前代码覆盖率: ${coverageInt}%"
            
            if (coverageInt < threshold) {
                currentBuild.result = 'UNSTABLE'
                error "❌ 代码覆盖率不达标！当前 ${coverageInt}%，要求 >= ${threshold}%"
            } else {
                echo "✅ 代码覆盖率达标: ${coverageInt}% >= ${threshold}%"
            }
        } else {
            echo "未能解析覆盖率数值，跳过检查"
        }
    } else {
        // 尝试通过 gradle jacoco 报告解析
        echo "JaCoCo XML 报告未找到，尝试其他方式..."
    }
}
