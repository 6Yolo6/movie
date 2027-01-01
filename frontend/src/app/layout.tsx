import React from 'react';
import { AntdRegistry } from '@ant-design/nextjs-registry';
import { ThemeProvider } from '../components/ThemeProvider';
import { I18nProvider } from '../components/I18nProvider';
import './globals.css';
import type { Metadata, Viewport } from 'next';
import { SITE_TITLE, SITE_DESCRIPTION } from '../lib/site';

export const viewport: Viewport = { themeColor: '#f6f8fb' };

export const metadata: Metadata = {
  title: SITE_TITLE,
  description: SITE_DESCRIPTION,
};

import Navbar from '../components/Navbar';
import SiteTelemetry from '../components/SiteTelemetry';
import SiteFooter from '../components/SiteFooter';

const RootLayout = ({ children }: React.PropsWithChildren) => (
  <html lang="en" suppressHydrationWarning>
    <head>
      <script dangerouslySetInnerHTML={{ __html: `try {
        const theme = localStorage.getItem('theme');
        if (theme === 'dark' || (theme !== 'light' && matchMedia('(prefers-color-scheme: dark)').matches)) {
          document.documentElement.classList.add('dark');
        }
      } catch {}` }} />
    </head>
    <body className="min-h-screen bg-background text-foreground">
      <AntdRegistry>
        <I18nProvider>
          <ThemeProvider>
            <React.Suspense fallback={<div className="h-[var(--nav-height)] bg-background" />}>
              <Navbar />
              <SiteTelemetry />
            </React.Suspense>
            <div id="page-content" tabIndex={-1} className="min-w-0 flex-1">{children}</div>
            <SiteFooter />
          </ThemeProvider>
        </I18nProvider>
      </AntdRegistry>
    </body>
  </html>
);

export default RootLayout;
