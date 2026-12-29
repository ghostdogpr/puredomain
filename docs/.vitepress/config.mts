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
      { text: 'Documentation', link: '/core-concepts' },
      { text: 'FAQ', link: '/faq' },
      { text: 'About', link: '/about' },
      { text: 'Scaladoc', link: 'https://javadoc.io/doc/com.github.ghostdogpr/puredomain-core_3/' },
    ],

    logo: '/puredomain.svg',

    sidebar: [
      {
        text: 'Documentation',
        items: [
          { text: 'Core concepts', link: '/core-concepts' },
          { text: 'Getting started', link: '/getting-started' },
          { text: 'Project setup', link: '/project-setup' }
        ]
      },
      {
        text: 'Domain model',
        items: [
          {
            text: 'Aggregates',
            link: '/aggregates',
            items: [
              { text: 'Event sourcing', link: '/event-sourcing' },
              { text: 'State machines', link: '/state-machines' }
            ]
          },
          { text: 'Views', link: '/views' },
          { text: 'Policies', link: '/policies' },
          { text: 'Time and deadlines', link: '/time-and-deadlines' },
          { text: 'Transactions', link: '/transactions' }
        ]
      },
      {
        text: 'Testing',
        items: [
          { text: 'Test runtime', link: '/test-runtime' },
          { text: 'Invariants', link: '/invariants' }
        ]
      },
      {
        text: 'Application',
        items: [
          { text: 'Runtime', link: '/runtime' },
          { text: 'Postgres', link: '/postgres' },
          { text: 'Deploying changes', link: '/deploying-changes' }
        ]
      },
      {
        text: 'Examples',
        items: [
          { text: 'Shop checkout', link: '/shop-checkout' },
          { text: 'Lesson bookings', link: '/lesson-bookings' },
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
