FROM node:22-bookworm-slim
WORKDIR /work
COPY package.json package-lock.json ./
RUN npm ci --include=dev --ignore-scripts
COPY tests/tax-transfer-e2e/*.mjs ./
CMD ["node", "runner.mjs"]
