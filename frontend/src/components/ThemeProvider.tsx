'use client';

import React, { createContext, ReactNode, useContext, useEffect, useRef, useState } from 'react';
import { App as AntdApp, ConfigProvider, theme as antdTheme } from 'antd';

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
        theme={{
          algorithm: theme === 'dark' ? antdTheme.darkAlgorithm : antdTheme.defaultAlgorithm,
          token: {
            fontSize: 16,
            colorPrimary: theme === 'dark' ? '#398bff' : '#0066cc',
            colorBgContainer: theme === 'dark' ? '#191c22' : '#ffffff',
            colorBgLayout: theme === 'dark' ? '#0d0f13' : '#f7f8fa',
            fontFamily: 'var(--system)',
            borderRadius: 10,
            borderRadiusLG: 16,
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
