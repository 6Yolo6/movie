import type { NextConfig } from "next";

const nextConfig: NextConfig = {
  reactCompiler: true,
  output: "standalone",
  cacheMaxMemorySize: 2 * 1024 * 1024,
  images: {
    unoptimized: true,
  },
};

export default nextConfig;
