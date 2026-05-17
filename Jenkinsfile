@Library('example-shared-lib@main') _ [已脱敏]

pipeline {
    agent any
    environment {
        PROJECT_NAME = 'jenkins-shared-lib'
        GITLAB_PROJECT_ID = '0' [已脱敏]
    }
    stages {
        stage('FOG AI 代码审查') {
            steps {
                script {
                    fogReview(projectId: env.GITLAB_PROJECT_ID, branch: env.GIT_BRANCH ?: 'main')
                }
            }
        }
        stage('Checkout') {
            steps { checkout scm }
        }
        stage('Build') {
            steps { echo 'Build stage' }
        }
    }
}
