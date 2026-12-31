type HomePosition = {
  spotlight?: string;
  shelf?: { category: string; movieId?: string; left: number; top: number };
};

// The catalog mounts after a client fetch, too late for native scroll restoration.
// Keep the bookmark on this history entry so a new visit starts at the top.
export function homePosition(): HomePosition {
  return typeof window === 'undefined' ? {} : window.history.state?.filmLibrary ?? {};
}

export function rememberHome(change: HomePosition) {
  try {
    window.history.replaceState({
      ...window.history.state,
      filmLibrary: { ...homePosition(), ...change },
    }, '');
  } catch {
    // Browsers can rate-limit history updates. Never block a link or a swipe.
  }
}
