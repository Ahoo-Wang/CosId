import {defineConfig} from 'vitepress'
import llmstxt from 'vitepress-plugin-llms'
import {copyOrDownloadAsMarkdownButtons} from 'vitepress-plugin-llms'
import {SITE_BASE} from "./configs/SITE_BASE";
import {head} from "./configs/head";
import {navbar as navbarEn} from "./configs/navbar.en";
import {navbar as navbarZh} from "./configs/navbar.zh";
import {sidebar as sidebarEn} from "./configs/sidebar.en";
import {sidebar as sidebarZh} from "./configs/sidebar.zh";
import {withMermaid} from "vitepress-plugin-mermaid";
import {readdirSync, readFileSync, writeFileSync} from "node:fs";
import {join} from "node:path";
import {fileURLToPath} from "node:url";

/**
 * The version in gradle.properties: the site is built from release tags, so this is the released version.
 * Pages write __COSID_VERSION__ where it belongs, also inside code blocks.
 */
const COSID_VERSION = readFileSync(fileURLToPath(new URL('../../../gradle.properties', import.meta.url)), 'utf8')
    .match(/^version=(.+)$/m)?.[1]?.trim() ?? 'latestVersion';

/**
 * The Markdown and text copies that vitepress-plugin-llms writes from the sources still hold the placeholder.
 */
function injectVersion(dir: string) {
    for (const entry of readdirSync(dir, {withFileTypes: true})) {
        const path = join(dir, entry.name);
        if (entry.isDirectory()) {
            injectVersion(path);
        } else if (/\.(md|txt)$/.test(entry.name)) {
            const content = readFileSync(path, 'utf8');
            if (content.includes('__COSID_VERSION__')) {
                writeFileSync(path, content.replaceAll('__COSID_VERSION__', COSID_VERSION));
            }
        }
    }
}

let hostname = 'https://cosid.ahoo.me/';
if (SITE_BASE == '/cosid/') {
    hostname = 'https://ahoowang.gitee.io/cosid/'
}

// https://vitepress.dev/reference/site-config
let userConfig = defineConfig({
    // A dead internal link fails the build; the "Build the site" job of integration-test.yml builds it on every pull
    // request that touches documentation/.
    // The Javadoc under /javadoc/ is copied in only by document-deploy.yml, and no page links to it from Markdown.
    ignoreDeadLinks: [/^\/javadoc\//],
    buildEnd(siteConfig) {
        injectVersion(siteConfig.outDir);
    },
    head: head,
    base: SITE_BASE,
    rewrites: {
        'en/:rest*': ':rest*'
    },
    sitemap: {
        hostname: hostname,
        transformItems: (items) => {
            items.push({
                url: `${hostname}javadoc/index.html`,
                changefreq: 'weekly',
                priority: 0.8
            })
            return items
        }
    },
    appearance: 'dark',
    mermaid: {
        theme: 'dark',
        themeVariables: {
            primaryColor: '#1e3a5f',
            primaryTextColor: '#e0e0e0',
            primaryBorderColor: '#4a9eed',
            lineColor: '#4a9eed',
            secondaryColor: '#2d4a3e',
            tertiaryColor: '#2d2d3d',
            background: '#1a1a2e',
            mainBkg: '#1e3a5f',
            nodeBorder: '#4a9eed',
            clusterBkg: '#16213e',
            titleColor: '#e0e0e0',
            edgeLabelBackground: '#1a1a2e'
        }
    },
    themeConfig: {
        logo: '/logo.png',
        siteTitle: 'CosId',
        editLink: {
            pattern: 'https://github.com/Ahoo-Wang/CosId/edit/main/documentation/docs/:path'
        },
        socialLinks: [
            {icon: 'github', link: 'https://github.com/Ahoo-Wang/CosId'},
            {icon: 'gitee', link: 'https://gitee.com/AhooWang/CosId'}
        ],
        aside: true,
        search: {provider: 'local',},
        externalLinkIcon: true,
        footer: {
            message: 'Released under the Apache 2.0 License.',
            copyright: 'Copyright © 2022-present <a href="https://github.com/Ahoo-Wang" target="_blank">Ahoo Wang</a>'
        },
    },
    vite: {
        plugins: [llmstxt({workDir: 'en', ignoreFiles: ['index.md', 'reference/blog/**']})]
    },
    markdown: {
        config(md) {
            md.use(copyOrDownloadAsMarkdownButtons)
            md.core.ruler.before('normalize', 'cosid-version', (state) => {
                state.src = state.src.replaceAll('__COSID_VERSION__', COSID_VERSION)
            })
        }
    },
    locales: {
        root: {
            label: 'English',
            lang: 'en-US',
            title: "CosId",
            description: "Universal, flexible, high-performance distributed ID generator",
            themeConfig: {
                lastUpdated: {
                    text: 'Last updated'
                },
                outline: {
                    label: 'On this page',
                    level: [2, 3]
                },
                // https://vitepress.dev/reference/default-theme-config
                nav: navbarEn,
                sidebar: sidebarEn,

                notFound: {
                    title: 'Page Not Found',
                    quote: 'The page you are looking for does not exist.',
                    linkText: 'Go back home'
                }
            }
        },
        zh: {
            label: '中文',
            lang: 'zh-CN',
            title: "CosId",
            description: "通用、灵活、高性能的分布式ID生成器",
            themeConfig: {
                lastUpdated: {
                    text: '上次更新'
                },
                outline: {
                    label: '本页目录',
                    level: [2, 3]
                },
                // https://vitepress.dev/reference/default-theme-config
                nav: navbarZh,
                sidebar: sidebarZh,
                notFound: {
                    title: '页面未找到',
                    quote: '你访问的页面不存在。',
                    linkText: '返回首页'
                }
            }
        }
    }
})

export default withMermaid(userConfig)