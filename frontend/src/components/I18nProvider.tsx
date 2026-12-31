'use client';

import { I18nextProvider } from 'react-i18next';
import i18n, { restoreClientLanguage } from '../../i18n';
import { ReactNode, startTransition, useEffect, useState } from 'react';

// Suspense boundaries can hydrate after the root effect has restored a saved
// language. Keep their English server snapshot separate from the live instance.
const initial = i18n.cloneInstance({ lng: 'en', initAsync: false });

export function I18nProvider({ children }: { children: ReactNode }) {
  const [instance, setInstance] = useState(initial);
  useEffect(() => {
    let active = true;
    async function restore() {
      try {
        await restoreClientLanguage();
      } catch {
        // Keep the bundled English strings if the lazy locale chunk fails.
      }
      if (active) startTransition(() => setInstance(i18n));
    }
    void restore();
    return () => { active = false; };
  }, []);
  return <I18nextProvider i18n={instance}>{children}</I18nextProvider>;
}
