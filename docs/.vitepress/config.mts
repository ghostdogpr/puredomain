import { defineConfig } from 'vitepress'

const description = "Business logic as plain code, for Scala"

export default defineConfig({
  base: '/puredomain/',
  title: "PureDomain",
  description,
  head: [
    ['link', { rel: 'icon', href: '/puredomain/favicon.png' }],
    ['script', { defer: '', src: 'https://cloud.umami.is/script.js', 'data-website-id': '2ba71608-2c44-4547-804e-ed78f3a41ad1' }],
    // VitePress does not add `base` to head entries, so these URLs are absolute.
    ['meta', { property: 'og:type', content: 'website' }],
    ['meta', { property: 'og:url', content: 'https://ghostdogpr.github.io/puredomain/' }],
    ['meta', { property: 'og:title', content: 'PureDomain' }],
    ['meta', { property: 'og:description', content: description }],
    ['meta', { property: 'og:image', content: 'https://ghostdogpr.github.io/puredomain/og.png' }],
    ['meta', { property: 'og:image:width', content: '1200' }],
    ['meta', { property: 'og:image:height', content: '630' }],
    ['meta', { property: 'og:image:alt', content: 'PureDomain logo (a desk globe made of Scala bars) above the title PureDomain: Business logic as plain code' }],
    ['meta', { name: 'twitter:card', content: 'summary_large_image' }]
  ],

  themeConfig: {
    nav: [
      { text: 'Home', link: '/' },
      { text: 'Documentation', link: '/getting-started' },
      { text: 'FAQ', link: '/faq' },
      { text: 'About', link: '/about' },
      { text: 'Scaladoc', link: 'https://javadoc.io/doc/com.github.ghostdogpr/puredomain-core_3/' },
    ],

    logo: '/puredomain.svg',

    sidebar: [
      {
        text: 'Start',
        items: [
          { text: 'Getting started', link: '/getting-started' },
          { text: 'Why PureDomain?', link: '/why-puredomain' },
          { text: 'Modelling your business', link: '/modelling' }
        ]
      },
      {
        text: 'Writing the rules',
        items: [
          { text: 'Aggregates', link: '/aggregates' },
          { text: 'State machines', link: '/state-machines' },
          { text: 'Events and views', link: '/events-and-views' },
          { text: 'Policies', link: '/policies' },
          { text: 'Time and deadlines', link: '/time-and-deadlines' }
        ]
      },
      {
        text: 'Checking them',
        items: [
          { text: 'Testing', link: '/testing' },
          { text: 'Invariants', link: '/invariants' }
        ]
      },
      {
        text: 'Running them',
        items: [
          { text: 'Project setup', link: '/project-setup' },
          { text: 'Runtime', link: '/runtime' },
          { text: 'Deploying changes', link: '/deploying-changes' }
        ]
      },
      {
        text: 'Examples',
        items: [
          { text: 'The shop', link: '/shop' },
          { text: 'Blackbird Air', link: 'https://github.com/ghostdogpr/puredomain/tree/main/examples/airport' }
        ]
      },
      {
        text: 'FAQ', link: '/faq'
      },
      {
        text: 'About', link: '/about'
      }
    ],

    socialLinks: [
      { icon: 'github', link: 'https://github.com/ghostdogpr/puredomain' }
    ],

    search: {
      provider: 'local'
    }
  }
})
