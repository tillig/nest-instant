FROM node:22-slim

WORKDIR /usr/src/app
COPY package.json ./
RUN npm install --omit=dev
COPY src ./src

ENV NODE_ENV=production
EXPOSE 8080
CMD ["node", "src/index.js"]
