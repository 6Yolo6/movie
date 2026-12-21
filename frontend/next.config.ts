import type { NextConfig } from "next";

const nextConfig: NextConfig = {
  reactCompiler: true,
  output: "standalone",
  cacheMaxMemorySize: 8 * 1024 * 1024,
  images: {
    unoptimized: true,
  },
};

export default nextConfig;
