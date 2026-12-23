import { readFileSync } from 'node:fs'
import { expect, it } from 'vitest'

const read = (name: string) => readFileSync(new URL(`../../${name}`, import.meta.url), 'utf8')

// The runner skips the browser download, so it has only the browsers its base image carries.
it('runs the Playwright version whose browsers the base image carries', () => {
  const image = /^FROM mcr\.microsoft\.com\/playwright:v([\d.]+)-/m.exec(read('Dockerfile'))?.[1]
  const manifest = JSON.parse(read('package.json')) as { dependencies: Record<string, string> }
  expect(image).toBeDefined()
  expect(manifest.dependencies['@playwright/test']).toBe(image)
})
