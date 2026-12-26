/** @type {import('next').NextConfig} */
const nextConfig = {
  reactStrictMode: true,
  output: process.env.BUILD_STANDALONE === "true" ? "standalone" : undefined,
  async rewrites() {
    if (process.env.NODE_ENV !== "production" || Boolean(process.env.INTERNAL_API_URL)) {
      const target = (process.env.INTERNAL_API_URL || "http://localhost:8080").replace(/\/+$/, "");
      return [
        {
          source: "/api/v1/:path*",
          destination: `${target}/api/v1/:path*`,
        },
      ];
    }
    return [];
  },
};

export default nextConfig;
