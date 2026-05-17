# Jenkins Shared Library - CI/CD 自动化流水线

Jenkins Shared Library 是一套可复用的 Jenkins Pipeline 函数库，为多项目提供统一的 CI/CD 流水线能力。

## 功能模块

| 模块 | 文件 | 说明 |
|------|------|------|
| 统一流水线 | `vars/fogPipeline.groovy` | 声明式流水线入口，支持自动检测技术栈、智能选择测试组合 |
| 单元测试 | `vars/runTestsWithCoverage.groovy` | 自动运行测试并检查覆盖率红线 |
| SonarQube 扫描 | `vars/sonarScan.groovy` | 代码质量扫描 |
| Apifox 接口测试 | `vars/runApifoxTests.groovy` | API 接口自动化测试 |
| JMeter 压力测试 | `vars/runJMeterTests.groovy` | 性能压力测试 |
| 构建通知 | `vars/notifyFOG.groovy` | 构建结果通知 |

## 快速开始

在项目根目录创建 `Jenkinsfile`：

```groovy
@Library('fog-shared-lib') _
fogPipeline()
```

可选参数：

```groovy
fogPipeline(
    apifoxProjectId: 'your-project-id',
    apifoxEnabled: false,
    jmeterEnabled: false
)
```

## 触发与测试策略

| 触发方式 | 单元测试 | Apifox | JMeter | SonarQube |
|---------|:---:|:---:|:---:|:---:|
| Push feature 分支 | Y | N | N | Y |
| Push main/develop | Y | Y | N | Y |
| Merge Request | Y | Y | N | Y |
| 定时任务 | Y | Y | Y | Y |
| 手动构建 | 按勾选 | 按勾选 | 按勾选 | 按勾选 |

## 项目级配置

可通过仓库根目录的 `pipeline-config.json` 覆盖默认测试策略：

```json
{
  "tests": {
    "apifox": { "project_id": "xxx" },
    "jmeter": { "enabled": true }
  },
  "triggers": {
    "push": { "apifox": true }
  }
}
```

## 目录结构

```
├── vars/                   # Pipeline 函数
│   ├── fogPipeline.groovy
│   ├── runTestsWithCoverage.groovy
│   ├── runApifoxTests.groovy
│   ├── runJMeterTests.groovy
│   ├── sonarScan.groovy
│   └── notifyFOG.groovy
├── templates/              # Jenkinsfile 模板
│   ├── Jenkinsfile.template
│   └── Jenkinsfile.code-review
├── Jenkinsfile             # 本库自身的 Jenkinsfile
└── Jenkinsfile.template    # 项目接入用模板
```

## 技术栈支持

- Java (Maven / Gradle)
- Python (pytest)
- Node.js (npm / Jest)
- Kotlin (Gradle)
