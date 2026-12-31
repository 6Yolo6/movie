import React from 'react';
import { AntdRegistry } from '@ant-design/nextjs-registry';
import { ThemeProvider } from '../components/ThemeProvider';
import { I18nProvider } from '../components/I18nProvider';
import './globals.css';
import type { Metadata } from 'next';
import { SITE_TITLE, SITE_DESCRIPTION } from '../lib/site';

export const metadata: Metadata = {
  title: SITE_TITLE,
  description: SITE_DESCRIPTION,
};

import Navbar from '../components/Navbar';
import SiteTelemetry from '../components/SiteTelemetry';
import SiteFooter from '../components/SiteFooter';

const RootLayout = ({ children }: React.PropsWithChildren) => (
  <html lang="en" suppressHydrationWarning>
    <body className="min-h-screen bg-background text-foreground transition-colors">
      <AntdRegistry>
        <I18nProvider>
          <ThemeProvider>
            <React.Suspense fallback={<div className="h-16 bg-background" />}>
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
