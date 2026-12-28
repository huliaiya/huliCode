import { existsSync, readdirSync, readFileSync, writeFileSync, statSync } from 'node:fs'
import { dirname, resolve, sep } from 'node:path'
import { fileURLToPath } from 'node:url'
import { defineConfig } from 'vitepress'

const __dirname = dirname(fileURLToPath(import.meta.url))

const base = '/huliCode/'
const siteUrl = 'https://huliaiya.github.io/huliCode'

// 部署板块在每个侧边栏（使用手册 / 进阶教程 / 部署页本身）都出现，避免只在 /deploy/ 下才看得到
const zhDeploySidebarGroup = {
  text: '部署',
  items: [
    { text: '部署总览', link: '/deploy/' },
    { text: '复刻部署自己的公益站', link: '/deploy/gateway' },
    { text: '邮箱注册与发信配置', link: '/deploy/email-registration' },
    { text: 'GitHub 登录配置', link: '/deploy/github-login' },
    { text: 'Gitee 一键授权配置', link: '/deploy/gitee-auth' },
    { text: '管理后台', link: '/deploy/admin' }
  ]
}

const enDeploySidebarGroup = {
  text: 'Deployment',
  items: [
    { text: 'Deployment Overview', link: '/en/deploy/' },
    { text: 'Self-host Your Own Public Station', link: '/en/deploy/gateway' },
    { text: 'Email Registration & Sending Setup', link: '/en/deploy/email-registration' },
    { text: 'GitHub Sign-in Setup', link: '/en/deploy/github-login' },
    { text: 'Gitee One-tap Authorization', link: '/en/deploy/gitee-auth' },
    { text: 'Admin Console', link: '/en/deploy/admin' }
  ]
}

/** 将 /md/ 后的相对路径解析为 mdRoot 内的真实文件；拒绝路径穿越与目录外目标。 */
function resolveMdFile(mdRoot: string, rel: string): string | null {
  let decoded: string
  try {
    decoded = decodeURIComponent(rel)
  } catch {
    return null
  }
  const rootResolved = resolve(mdRoot)
  const filePath = resolve(rootResolved, decoded)
  if (filePath !== rootResolved && !filePath.startsWith(rootResolved + sep)) return null
  if (!existsSync(filePath) || !statSync(filePath).isFile()) return null
  return filePath
}

export default defineConfig({
  base,
  srcDir: './docs',
  locales: {
    root: {
      label: '简体中文',
      lang: 'zh-Hans'
    },
    en: {
      label: 'English',
      lang: 'en',
      title: 'HuliCode',
      titleTemplate: ':title | HuliCode - AI Coding Tool & Terminal on Android',
      description: 'HuliCode is an open-source AI coding and mobile workstation tool for Android. It ships with a built-in Linux container and terminal, letting the AI Agent read and write files, run shell commands and builds on its own — with deep integration of the MCP protocol, Git version control and remote SSH development.',
      head: [
        ['meta', { name: 'keywords', content: 'HuliCode, Android AI coding, mobile development, Linux terminal, PRoot, Termux, AI Agent, MCP, code editor, Git client, mobile workstation, remote SSH' }],
        ['meta', { property: 'og:title', content: 'HuliCode - AI Coding Tool & Linux Terminal on Android' }],
        ['meta', { property: 'og:description', content: 'An open-source AI coding tool for Android with a built-in Linux container and terminal. AI Agent edits code, runs commands and builds; supports MCP tools, Git and remote SSH.' }],
        ['meta', { name: 'twitter:title', content: 'HuliCode - AI Coding Tool & Linux Terminal on Android' }],
        ['meta', { name: 'twitter:description', content: 'An open-source AI coding tool for Android with a built-in Linux container and terminal. AI Agent edits code, runs commands and builds; supports MCP tools, Git and remote SSH.' }]
      ],
      themeConfig: {
        nav: [
          { text: 'Guide', link: '/en/guide/quick-start', activeMatch: '/en/guide/' },
          { text: 'Advanced Tutorials', link: '/en/advanced/build-android-app', activeMatch: '/en/advanced/' },
          { text: 'Deployment', link: '/en/deploy/', activeMatch: '/en/deploy/' },
          { text: 'Download', link: 'https://github.com/huliaiya/huliCode/releases/latest' },
          { text: 'User Agreement', link: '/en/terms' },
          { text: 'Privacy', link: '/en/privacy' }
        ],
        sidebar: {
          '/en/guide/': [
            {
              text: 'Getting Started',
              items: [
                { text: 'Must Read', link: '/en/guide/must-read' },
                { text: 'Quick Start', link: '/en/guide/quick-start' },
                { text: 'Feature Overview', link: '/en/guide/overview' },
                { text: 'Video Tutorials', link: '/en/guide/video-tutorials' },
                { text: 'Free Vendors', link: '/en/guide/free-providers' }
              ]
            },
            enDeploySidebarGroup,
            {
              text: 'Core Workflow',
              items: [
                { text: 'Chat Interface Tour', link: '/en/guide/chat' },
                { text: 'Three Modes (Build / Plan / Auto)', link: '/en/guide/modes' },
                { text: 'Session Goals', link: '/en/guide/goal' },
                { text: 'Checkpoints & Undo', link: '/en/guide/checkpoint' },
                { text: 'Terminal', link: '/en/guide/terminal' },
                { text: 'Built-in Browser', link: '/en/guide/browser' },
                { text: 'File Browsing & Code Editing', link: '/en/guide/files' },
                { text: 'Git Version Control', link: '/en/guide/git' },
                { text: 'Tool Catalog', link: '/en/guide/tools' },
                { text: 'Tablet & Large-screen Adaptation', link: '/en/guide/tablet' }
              ]
            },
            {
              text: 'Models & Usage',
              items: [
                { text: 'AI Vendors & Models', link: '/en/guide/providers' },
                { text: 'Default & Dedicated Models', link: '/en/guide/default-models' },
                { text: 'Token Statistics & Cost', link: '/en/guide/token-stats' }
              ]
            },
            {
              text: 'Execution Environment',
              items: [
                { text: 'Container & Images', link: '/en/guide/container' },
                { text: 'Remote SSH Mode', link: '/en/guide/remote-ssh' },
                { text: 'Workspace Sync', link: '/en/guide/sync' },
                { text: 'Network Proxy', link: '/en/guide/proxy' }
              ]
            },
            {
              text: 'Extensions',
              items: [
                { text: 'MCP Servers', link: '/en/guide/mcp' },
                { text: 'Skills', link: '/en/guide/skills' },
                { text: 'Subagents', link: '/en/guide/subagent' },
                { text: 'Plugins', link: '/en/guide/plugins' },
                { text: 'Message Bridge', link: '/en/guide/im-bridge' },
                { text: 'AI Group Chat', link: '/en/guide/group-chat' },
                { text: 'Shizuku Tool', link: '/en/guide/shizuku' },
                { text: 'Custom Prompts', link: '/en/guide/custom-prompts' },
                { text: 'Memory & Project Rules', link: '/en/guide/memory' }
              ]
            },
            {
              text: 'Settings & Maintenance',
              items: [
                { text: 'Settings Overview', link: '/en/guide/settings' },
                { text: 'Super Island & Fox Floating Window', link: '/en/guide/super-island' },
                { text: 'Preferences', link: '/en/guide/general' },
                { text: 'Appearance & Language', link: '/en/guide/appearance' },
                { text: 'Tool Authorization', link: '/en/guide/permissions' },
                { text: 'App Permissions', link: '/en/guide/app-permissions' },
                { text: 'Credentials', link: '/en/guide/credentials' },
                { text: 'Background Running', link: '/en/guide/background-run' },
                { text: 'Push Notifications', link: '/en/guide/push-notifications' },
                { text: 'Logs & Troubleshooting', link: '/en/guide/logs' },
                { text: 'Common Error Messages', link: '/en/guide/error-codes' },
                { text: 'Storage', link: '/en/guide/storage' },
                { text: 'Session Management', link: '/en/guide/session-management' },
                { text: 'Backup & Restore', link: '/en/guide/backup' },
                { text: 'FAQ', link: '/en/guide/faq' },
                { text: 'Changelog', link: '/en/guide/changelog' },
                { text: 'Sponsor', link: '/en/guide/sponsor' },
                { text: 'About & Updates', link: '/en/guide/about' },
                { text: 'User Agreement', link: '/en/terms' },
                { text: 'Privacy Policy', link: '/en/privacy' }
              ]
            }
          ],
          '/en/deploy/': [enDeploySidebarGroup],
          '/en/advanced/': [
            enDeploySidebarGroup,
            {
              text: 'Environment Setup',
              items: [
                { text: 'Build Android Apps in the Container', link: '/en/advanced/build-android-app' },
                { text: 'Build Flutter Apps in the Container', link: '/en/advanced/build-flutter-app' },
                { text: 'Build Flutter Release APKs in the Container', link: '/en/advanced/build-flutter-release' },
                { text: 'Install Playwright Browser Automation', link: '/en/advanced/playwright-mcp' }
              ]
            },
            {
              text: 'Device Debugging',
              items: [
                { text: 'Debug Other Devices with adb over Wi-Fi', link: '/en/advanced/adb-wireless-debug' }
              ]
            },
            {
              text: 'Models & Reasoning',
              items: [
                { text: 'Reasoning Effort & Disabling Reasoning', link: '/en/advanced/reasoning-modes' }
              ]
            },
            {
              text: 'Extension Development',
              items: [
                { text: 'Custom Panel', link: '/en/advanced/dashboard-cards' },
                {
                  text: 'Plugin Development',
                  collapsed: false,
                  items: [
                    {
                      text: 'Getting Started & Delivery',
                      items: [
                        { text: 'Development Overview', link: '/en/advanced/plugin/' },
                        { text: 'Quick Start', link: '/en/advanced/plugin/quick-start' },
                        { text: 'TypeScript + Vue Development and Build', link: '/en/advanced/plugin/source-build' },
                        { text: 'Packaging, Import and Troubleshooting', link: '/en/advanced/plugin/packaging' }
                      ]
                    },
                    {
                      text: 'Capability Reference',
                      items: [
                        { text: 'plugin.json Manifest Reference', link: '/en/advanced/plugin/manifest' },
                        { text: 'AI Tools and Plugin Runtime', link: '/en/advanced/plugin/tools-runtime' },
                        { text: 'Plugin Pages and Host APIs', link: '/en/advanced/plugin/ui-pages' },
                        { text: 'Page Styles, Components and Events', link: '/en/advanced/plugin/ui-components' },
                        { text: 'Skills, Subagents and MCP', link: '/en/advanced/plugin/skills-agents-mcp' },
                        { text: 'Model Handles and Streaming Calls', link: '/en/advanced/plugin/model-handles' },
                        { text: 'Lifecycle Hooks', link: '/en/advanced/plugin/hooks' },
                        { text: 'System Overlay', link: '/en/advanced/plugin/overlay' },
                        { text: 'Shizuku and Plugin Providers', link: '/en/advanced/plugin/shizuku-providers' }
                      ]
                    }
                  ]
                }
              ]
            }
          ]
        },
        outline: { label: 'On this page', level: [2, 3] },
        docFooter: { prev: 'Previous', next: 'Next' },
        lastUpdatedText: 'Last updated',
        darkModeSwitchLabel: 'Theme',
        lightModeSwitchTitle: 'Switch to light mode',
        darkModeSwitchTitle: 'Switch to dark mode',
        sidebarMenuLabel: 'Menu',
        returnToTopLabel: 'Back to top',
        editLink: {
          pattern: 'https://github.com/huliaiya/huliCode/edit/main/docs-site/docs/:path',
          text: 'Edit this page on GitHub'
        },
        footer: {
          message: 'Open source under GPL-3.0',
          copyright: 'Copyright © 2026-present HuliCode'
        }
      }
    }
  },
  title: 'HuliCode',
  titleTemplate: ':title | HuliCode - 手机端 AI 编程工具与终端',
  description: 'HuliCode 是一款开源的 Android 端 AI 编程与移动工作站工具。内置 Linux 容器与终端环境，AI Agent 可自主读写文件、执行 Shell 命令与运行构建，深度集成 MCP 协议、Git 版本控制与远程 SSH 开发。',
  // GitHub Pages 不支持无扩展名路径的 rewrite，cleanUrls 关掉后站内链接带上 .html 才能直接打开
  cleanUrls: false,
  lastUpdated: true,
  sitemap: {
    hostname: `${siteUrl}/`
  },
  head: [
    ['link', { rel: 'icon', href: `${base}logo.png`, type: 'image/png' }],
    ['meta', { name: 'theme-color', content: '#3c8772' }],
    ['meta', { name: 'keywords', content: 'HuliCode, Android AI 编程, 手机编程, 移动端开发, Linux 终端, PRoot, Termux, AI Agent, MCP 协议, 手机代码编辑器, Git 客户端, 移动工作站, 手机跑终端, 远程 SSH 开发' }],
    ['meta', { name: 'author', content: 'HuliCode Team' }],
    ['meta', { property: 'og:type', content: 'website' }],
    ['meta', { property: 'og:site_name', content: 'HuliCode' }],
    ['meta', { property: 'og:title', content: 'HuliCode - 手机端 AI 编程工具与内置 Linux 终端' }],
    ['meta', { property: 'og:description', content: 'Android 端全功能 AI 编程工具：内置 Linux 容器与终端、AI Agent 自动修改代码与执行命令、MCP 工具扩展、Git 版本管理与远程 SSH 连接。' }],
    ['meta', { property: 'og:image', content: `${siteUrl}/logo.png` }],
    ['meta', { property: 'og:url', content: `${siteUrl}/` }],
    ['meta', { name: 'twitter:card', content: 'summary_large_image' }],
    ['meta', { name: 'twitter:title', content: 'HuliCode - 手机端 AI 编程工具与内置 Linux 终端' }],
    ['meta', { name: 'twitter:description', content: 'Android 端全功能 AI 编程工具：内置 Linux 容器与终端、AI Agent 自动修改代码与执行命令、MCP 工具扩展、Git 版本管理与远程 SSH 连接。' }],
    ['meta', { name: 'twitter:image', content: `${siteUrl}/logo.png` }]
  ],
  themeConfig: {
    nav: [
      { text: '使用手册', link: '/guide/quick-start', activeMatch: '/guide/' },
      { text: '进阶教程', link: '/advanced/build-android-app', activeMatch: '/advanced/' },
      { text: '部署', link: '/deploy/', activeMatch: '/deploy/' },
      { text: '下载', link: 'https://github.com/huliaiya/huliCode/releases/latest' },
      { text: '用户协议', link: '/terms' },
      { text: '隐私政策', link: '/privacy' }
    ],
    sidebar: {
      '/guide/': [
        {
          text: '入门',
          items: [
            { text: '必看', link: '/guide/must-read' },
            { text: '快速上手', link: '/guide/quick-start' },
            { text: '功能总览', link: '/guide/overview' },
            { text: '视频教程', link: '/guide/video-tutorials' },
            { text: '免费供应商', link: '/guide/free-providers' },
          ]
        },
        zhDeploySidebarGroup,
        {
          text: '核心工作流',
          items: [
            { text: '聊天界面导览', link: '/guide/chat' },
            { text: '三种模式（Build / Plan / Auto）', link: '/guide/modes' },
            { text: '会话目标（Goal）', link: '/guide/goal' },
            { text: '检查点与撤销', link: '/guide/checkpoint' },
            { text: '终端', link: '/guide/terminal' },
            { text: '内置浏览器', link: '/guide/browser' },
            { text: '文件浏览与代码编辑', link: '/guide/files' },
            { text: 'Git 版本管理', link: '/guide/git' },
            { text: '工具清单', link: '/guide/tools' },
            { text: '平板与大屏适配', link: '/guide/tablet' }
          ]
        },
        {
          text: '模型与用量',
          items: [
            { text: 'AI 供应商与模型', link: '/guide/providers' },
            { text: '默认与专用模型', link: '/guide/default-models' },
            { text: 'Token 统计与费用', link: '/guide/token-stats' }
          ]
        },
        {
          text: '执行环境',
          items: [
            { text: '容器与镜像', link: '/guide/container' },
            { text: '远程 SSH 模式', link: '/guide/remote-ssh' },
            { text: '工作区同步', link: '/guide/sync' },
            { text: '网络代理', link: '/guide/proxy' }
          ]
        },
        {
          text: '扩展能力',
          items: [
            { text: 'MCP 服务器', link: '/guide/mcp' },
            { text: '技能', link: '/guide/skills' },
            { text: '子代理', link: '/guide/subagent' },
            { text: '插件', link: '/guide/plugins' },
            { text: '消息桥接', link: '/guide/im-bridge' },
            { text: 'AI 群聊', link: '/guide/group-chat' },
            { text: 'Shizuku 工具', link: '/guide/shizuku' },
            { text: '自定义提示词', link: '/guide/custom-prompts' },
            { text: '记忆与项目规则', link: '/guide/memory' }
          ]
        },
        {
          text: '设置与维护',
          items: [
            { text: '设置总览', link: '/guide/settings' },
            { text: '超级岛与小狐狸悬浮窗', link: '/guide/super-island' },
            { text: '偏好设置', link: '/guide/general' },
            { text: '外观与语言', link: '/guide/appearance' },
            { text: '工具授权', link: '/guide/permissions' },
            { text: '软件权限', link: '/guide/app-permissions' },
            { text: '凭证管理', link: '/guide/credentials' },
            { text: '后台运行', link: '/guide/background-run' },
            { text: '消息推送', link: '/guide/push-notifications' },
            { text: '日志与故障排查', link: '/guide/logs' },
            { text: '常见错误提示', link: '/guide/error-codes' },
            { text: '存储空间', link: '/guide/storage' },
            { text: '会话管理', link: '/guide/session-management' },
            { text: '备份与还原', link: '/guide/backup' },
            { text: '常见问题 FAQ', link: '/guide/faq' },
            { text: '更新日志', link: '/guide/changelog' },
            { text: '赞助', link: '/guide/sponsor' },
            { text: '关于与更新', link: '/guide/about' },
            { text: '用户协议', link: '/terms' },
            { text: '隐私政策', link: '/privacy' }
          ]
        }
      ],
      '/deploy/': [zhDeploySidebarGroup],
      '/advanced/': [
        zhDeploySidebarGroup,
        {
          text: '环境搭建',
          items: [
            { text: '在容器中编译 Android 应用', link: '/advanced/build-android-app' },
            { text: '在容器中编译 Flutter 应用', link: '/advanced/build-flutter-app' },
            { text: '在容器中构建 Flutter release APK', link: '/advanced/build-flutter-release' },
            { text: '安装 Playwright 浏览器自动化', link: '/advanced/playwright-mcp' }
          ]
        },
        {
          text: '设备调试',
          items: [
            { text: '用 adb 无线调试其他设备', link: '/advanced/adb-wireless-debug' }
          ]
        },
        {
          text: '模型与推理',
          items: [
            { text: '思考强度与关闭思考', link: '/advanced/reasoning-modes' }
          ]
        },
        {
          text: '扩展开发',
          items: [
            { text: '自定义面板', link: '/advanced/dashboard-cards' },
            {
              text: '插件开发',
              collapsed: false,
              items: [
                {
                  text: '入门与交付',
                  items: [
                    { text: '开发总览', link: '/advanced/plugin/' },
                    { text: '快速开始', link: '/advanced/plugin/quick-start' },
                    { text: 'TypeScript + Vue 开发与构建', link: '/advanced/plugin/source-build' },
                    { text: '打包、导入与排错', link: '/advanced/plugin/packaging' }
                  ]
                },
                {
                  text: '能力参考',
                  items: [
                    { text: 'plugin.json 清单参考', link: '/advanced/plugin/manifest' },
                    { text: 'AI 工具与插件运行时', link: '/advanced/plugin/tools-runtime' },
                    { text: '插件页面与宿主接口', link: '/advanced/plugin/ui-pages' },
                    { text: '页面样式、组件与事件', link: '/advanced/plugin/ui-components' },
                    { text: '技能、子代理与 MCP', link: '/advanced/plugin/skills-agents-mcp' },
                    { text: '模型句柄与流式调用', link: '/advanced/plugin/model-handles' },
                    { text: '生命周期 Hooks', link: '/advanced/plugin/hooks' },
                    { text: '系统浮层', link: '/advanced/plugin/overlay' },
                    { text: 'Shizuku 与插件提供商', link: '/advanced/plugin/shizuku-providers' }
                  ]
                }
              ]
            }
          ]
        }
      ]
    },
    socialLinks: [
      { icon: 'github', link: 'https://github.com/huliaiya/huliCode' }
    ],
    search: {
      provider: 'local'
    },
    outline: { label: '页面导航', level: [2, 3] },
    docFooter: { prev: '上一页', next: '下一页' },
    lastUpdatedText: '最后更新于',
    darkModeSwitchLabel: '主题',
    lightModeSwitchTitle: '切换到浅色模式',
    darkModeSwitchTitle: '切换到深色模式',
    sidebarMenuLabel: '菜单',
    returnToTopLabel: '回到顶部',
    editLink: {
      pattern: 'https://github.com/huliaiya/huliCode/edit/main/docs-site/docs/:path',
      text: '在 GitHub 上编辑此页'
    },
    footer: {
      message: '基于 GPL-3.0 协议开源',
      copyright: 'Copyright © 2026-至今 HuliCode'
    }
  },
  vite: {
    plugins: [
      {
        name: 'serve-raw-md',
        configureServer(server) {
          server.middlewares.use((req, res, next) => {
            if (req.url && req.url.startsWith('/md/')) {
              const rel = req.url.slice(4).split('?')[0].split('#')[0]
              const filePath = resolveMdFile(resolve(__dirname, '../docs'), rel)
              if (filePath) {
                res.setHeader('Content-Type', 'text/plain; charset=utf-8')
                res.setHeader('Access-Control-Allow-Origin', '*')
                res.end(readFileSync(filePath, 'utf-8'))
                return
              }
            }
            next()
          })
        },
        configurePreviewServer(server) {
          server.middlewares.use((req, res, next) => {
            if (req.url && req.url.startsWith('/md/')) {
              const rel = req.url.slice(4).split('?')[0].split('#')[0]
              const filePath = resolveMdFile(resolve(__dirname, 'dist/md'), rel)
              if (filePath) {
                res.setHeader('Content-Type', 'text/plain; charset=utf-8')
                res.setHeader('Access-Control-Allow-Origin', '*')
                res.end(readFileSync(filePath, 'utf-8'))
                return
              }
            }
            next()
          })
        }
      }
    ]
  }
})
