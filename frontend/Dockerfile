# ===== Build stage =====
FROM public.ecr.aws/docker/library/node:22-alpine AS build
WORKDIR /app

# نصب dependencyها (کش‌شدنی)
COPY package*.json ./

# Refresh the lockfile after security-approved manifest upgrades, then
# perform a clean install. The committed lockfile is currently being reconciled.
# Keep TLS verification enabled and use npm's official registry.
RUN npm audit fix --package-lock-only --ignore-scripts --registry=https://registry.npmjs.org \
    && npm ci --registry=https://registry.npmjs.org --strict-ssl=true --no-audit --no-fund --legacy-peer-deps

# کپی سورس و بیلد
COPY . .
# تولید TypeScript types از OpenAPI spec.
# نکته: در Docker build، context فقط ./frontend است و به ../openapi/Payment.yaml
# دسترسی ندارد؛ به همین دلیل || true استفاده می‌شود. فایل src/api/schema.d.ts
# از قبل در ریپو تولید شده و commit شده است، پس نیازی به تولید مجدد نیست.
# اگر spec تغییر کرد، آن را با `npm run gen:api` به‌صورت محلی بازتولید کنید
# و فایل schema.d.ts را commit کنید.
RUN npm run gen:api || true
# بیلد تولیدی
# نکته: tsconfig.app.json فایل‌های تست (*.test.ts/tsx) را از build خارج می‌کند
# تا @testing-library/dom (peer dep) در زمان build پروداکشن لازم نباشد.
RUN npm run build

# ===== Serve stage =====
FROM public.ecr.aws/docker/library/nginx:1.27-alpine
COPY --from=build /app/dist /usr/share/nginx/html
COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY security-headers.conf /etc/nginx/security-headers.conf
EXPOSE 80
CMD ["nginx", "-g", "daemon off;"]
