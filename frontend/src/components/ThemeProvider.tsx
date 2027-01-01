'use client';

import React, { createContext, ReactNode, useContext, useEffect, useRef, useState } from 'react';
import { App as AntdApp, ConfigProvider, theme as antdTheme } from 'antd';
import enUS from 'antd/locale/en_US';
import zhCN from 'antd/locale/zh_CN';
import { useTranslation } from 'react-i18next';

type Theme = 'light' | 'dark';

interface ThemeContextType {
  theme: Theme;
  toggleTheme: () => void;
}

const ThemeContext = createContext<ThemeContextType | undefined>(undefined);

const readClientTheme = (): Theme => {
  try {
    const savedTheme = window.localStorage.getItem('theme');
    if (savedTheme === 'dark' || savedTheme === 'light') return savedTheme;
    return window.matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light';
  } catch {
    return 'light';
  }
};

export const ThemeProvider = ({ children }: { children: ReactNode }) => {
  const { i18n } = useTranslation();
  const [theme, setTheme] = useState<Theme>('light');
  const hydratedRef = useRef(false);

  useEffect(() => {
    if (hydratedRef.current) return;
    hydratedRef.current = true;
    const resolved = readClientTheme();
    document.documentElement.classList.remove('light', 'dark');
    document.documentElement.classList.add(resolved);
    if (resolved !== 'light') {
      queueMicrotask(() => setTheme(resolved));
    }
  }, []);

  useEffect(() => {
    document.querySelector('meta[name="theme-color"]')?.setAttribute('content', theme === 'dark' ? '#0c1220' : '#f6f8fb');
  }, [theme]);

  const toggleTheme = () => {
    setTheme((prevTheme) => {
      const nextTheme: Theme = prevTheme === 'light' ? 'dark' : 'light';
      try {
        window.localStorage.setItem('theme', nextTheme);
      } catch { /* storage unavailable */ }
      document.documentElement.classList.remove('light', 'dark');
      document.documentElement.classList.add(nextTheme);
      return nextTheme;
    });
  };

  return (
    <ThemeContext.Provider value={{ theme, toggleTheme }}>
      <ConfigProvider
        // Ant Design mounts a LocaleProvider only for a defined locale. Keep forms mounted across switches.
        locale={i18n.language === 'zh' ? zhCN : enUS}
        button={{ autoInsertSpace: false }}
        theme={{
          algorithm: theme === 'dark' ? antdTheme.darkAlgorithm : antdTheme.defaultAlgorithm,
          token: {
            fontSize: 16,
            colorPrimary: theme === 'dark' ? '#428af5' : '#185bca',
            colorTextSecondary: theme === 'dark' ? '#adbcd1' : '#5c687c',
            colorTextPlaceholder: theme === 'dark' ? '#99a9c0' : '#627187',
            colorLink: theme === 'dark' ? '#8ec1ff' : '#185bca',
            colorLinkHover: theme === 'dark' ? '#bad8ff' : '#134eab',
            colorBgContainer: theme === 'dark' ? '#161f30' : '#ffffff',
            colorBgLayout: theme === 'dark' ? '#0c1220' : '#f6f8fb',
            fontFamily: 'var(--system)',
            borderRadius: 9,
            borderRadiusLG: 14,
            controlHeight: 40,
            controlHeightLG: 46,
          },
          components: {
            Button: { fontWeight: 560, primaryShadow: 'none', defaultShadow: 'none' },
            Tabs: { horizontalItemGutter: 24 },
            Card: { boxShadowTertiary: 'none' },
          },
        }}
      >
        <AntdApp className="flex min-h-screen flex-col">
          {children}
        </AntdApp>
      </ConfigProvider>
    </ThemeContext.Provider>
  );
};

export const useTheme = () => {
  const context = useContext(ThemeContext);
  if (context === undefined) {
    throw new Error('useTheme must be used within a ThemeProvider');
  }
  return context;
};
