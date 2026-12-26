# The in-cluster browser runner. The edge Worker in src/edge deploys with wrangler, not here.
# The image carries the browsers of one Playwright version, and the browser download is skipped
# below, so its tag and @playwright/test in package.json move together (src/runner/image.test.ts).
FROM mcr.microsoft.com/playwright:v1.66.1-noble
WORKDIR /app
ENV PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1
COPY package.json pnpm-lock.yaml pnpm-workspace.yaml ./
RUN npm install -g pnpm@10.28.0 && pnpm install --frozen-lockfile --prod
COPY tsconfig.json playwright.config.ts ./
COPY src/shared ./src/shared
COPY src/runner ./src/runner
USER pwuser
ENTRYPOINT ["npx", "playwright", "test"]
