def call(String projectKey = env.JOB_NAME) {
    if (!projectKey) {
        error "sonarScan: projectKey 不能为空"
    }

    // Java Maven
    if (fileExists('pom.xml')) {
        echo "检测到 Maven 项目，执行 SonarQube 扫描..."
        withSonarQubeEnv('MySonar') {
            sh "mvn clean verify sonar:sonar -Dsonar.projectKey=${projectKey} -Dsonar.sourceEncoding=UTF-8"
        }
    }
    // Java / Kotlin Gradle
    else if (fileExists('build.gradle') || fileExists('build.gradle.kts')) {
        if (fileExists('gradlew')) {
            echo "检测到 Gradle 项目，执行 SonarQube 扫描..."
            withSonarQubeEnv('MySonar') {
                sh "./gradlew sonarqube -Dsonar.projectKey=${projectKey} -Dsonar.sourceEncoding=UTF-8"
            }
        } else {
            echo "警告: 有 build.gradle 但缺少 gradlew，跳过 SonarQube 扫描"
        }
    }
    // React / Vue / 前端
    else if (fileExists('package.json')) {
        echo "检测到前端项目，执行 SonarQube 扫描..."
        writeFile file: 'sonar-project.properties', text: """sonar.projectKey=${projectKey}
sonar.sources=src
sonar.exclusions=node_modules/**,dist/**,build/**,coverage/**
sonar.language=js
sonar.sourceEncoding=UTF-8
"""
        withSonarQubeEnv('MySonar') {
            sh "sonar-scanner"
        }
    }
    // Python
    else if (fileExists('requirements.txt') || fileExists('setup.py') || fileExists('pyproject.toml')) {
        echo "检测到 Python 项目，执行 SonarQube 扫描..."
        writeFile file: 'sonar-project.properties', text: """sonar.projectKey=${projectKey}
sonar.sources=.
sonar.exclusions=venv/**,__pycache__/**,*.pyc,tests/**
sonar.language=py
sonar.sourceEncoding=UTF-8
"""
        withSonarQubeEnv('MySonar') {
            sh "sonar-scanner"
        }
    }
    else {
        echo "未识别的技术栈（未找到 pom.xml / build.gradle / package.json / requirements.txt），跳过 SonarQube 扫描"
    }
}