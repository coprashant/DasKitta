import { useState, useEffect, useRef } from "react";
import { Link, useLocation } from "react-router-dom";
import { useAuth } from "../../hooks/useAuth";
import { useTheme } from "../../context/ThemeContext";
import { useAccount } from "../../hooks/useAccount";
import { useNotifications } from "../../hooks/useNotifications";
import NotificationPanel from "../NotificationPanel/NotificationPanel";
import { usePWAInstall } from "../PWAInstall";
import {
  IconBell, SunIcon, MoonIcon, IconUser, IconCheckSmall,
  IconPlus, SettingsIcon, SignOutIcon, UsersIcon, IconDownload, IconShare, IconClose
} from "../Icons";
import "./Navbar.css";

const authLinks = [
  { path: "/dashboard", label: "Dashboard" },
  { path: "/nepse",     label: "Nepse"     },
  { path: "/ipo/apply", label: "Apply IPO" },
  { path: "/ipo/result", label: "Results"   },
  { path: "/portfolio", label: "Portfolio" },
];

const secondaryLinks = [
  { path: "/history", label: "History" },
];

const guestLinks = [
  { path: "/nepse", label: "Nepse" },
];

const ProfileDropdown = ({ onClose, showDownloadApp, onDownloadApp }) => {
  const { user, logout } = useAuth();
  const { accounts = [], activeAccount, setActiveAccount } = useAccount() || {};

  return (
      <div className="profile-dropdown" role="menu" aria-label="Profile menu">
        <div className="profile-dropdown-header">
          <div className="profile-dropdown-avatar">
            {user?.username?.[0]?.toUpperCase() ?? "U"}
          </div>
          <div className="profile-dropdown-user">
            <span className="profile-dropdown-name">{user?.username}</span>
            <span className="profile-dropdown-email">{user?.email}</span>
          </div>
        </div>

        {accounts.length > 0 && (
            <>
              <div className="profile-dropdown-section-label">Switch account</div>
              <div className="profile-dropdown-accounts">
                {accounts.map((acc) => {
                  const active = activeAccount?.id === acc.id;
                  return (
                      <button
                          key={acc.id}
                          className={`profile-account-row${active ? " profile-account-row-active" : ""}`}
                          onClick={() => { setActiveAccount(acc); onClose(); }}
                          role="menuitem"
                      >
                        <div className="profile-account-avatar">
                          {acc.fullName?.[0]?.toUpperCase() ?? "?"}
                        </div>
                        <div className="profile-account-info">
                          <span className="profile-account-name">{acc.fullName}</span>
                          <span className="profile-account-meta">{acc.username}</span>
                        </div>
                        {active && (
                            <span className="profile-account-check"><IconCheckSmall size={10} /></span>
                        )}
                      </button>
                  );
                })}
              </div>
            </>
        )}

        <div className="profile-dropdown-divider" />

        <div className="profile-dropdown-actions">
          <Link to="/settings/accounts/add" className="profile-action-btn" onClick={onClose} role="menuitem">
            <IconPlus size={15} strokeWidth={2.5} /><span>Add account</span>
          </Link>
          <Link to="/settings/accounts" className="profile-action-btn" onClick={onClose} role="menuitem">
            <UsersIcon /><span>Manage accounts</span>
          </Link>
          <Link to="/settings/profile" className="profile-action-btn" onClick={onClose} role="menuitem">
            <SettingsIcon /><span>Settings</span>
          </Link>
          {showDownloadApp && (
              <button className="profile-action-btn" onClick={onDownloadApp} role="menuitem" type="button">
                <IconDownload /><span>Download App</span>
              </button>
          )}
        </div>

        <div className="profile-dropdown-divider" />

        <button
            className="profile-signout-btn"
            onClick={() => { logout(); onClose(); }}
            role="menuitem"
        >
          <SignOutIcon /><span>Sign out</span>
        </button>
      </div>
  );
};

const BellButton = () => {
  const [open, setOpen] = useState(false);
  const wrapRef = useRef(null);
  const buttonRef = useRef(null);
  const { unreadCount } = useNotifications();

  // closes the panel and puts focus back on the bell, for keyboard users
  const closePanel = () => {
    setOpen(false);
    buttonRef.current?.focus();
  };

  useEffect(() => {
    if (!open) return;
    const handler = (e) => {
      if (wrapRef.current && !wrapRef.current.contains(e.target)) setOpen(false);
    };
    document.addEventListener("mousedown", handler);
    return () => document.removeEventListener("mousedown", handler);
  }, [open]);

  useEffect(() => {
    if (!open) return;
    const handler = (e) => { if (e.key === "Escape") closePanel(); };
    document.addEventListener("keydown", handler);
    return () => document.removeEventListener("keydown", handler);
  }, [open]);

  // Clean state toggle without automatic read side-effects
  const handleToggle = () => {
    setOpen((prev) => !prev);
  };

  return (
      <div className="bell-btn-wrap" ref={wrapRef}>
        <button
            ref={buttonRef}
            className={`navbar-bell-btn${open ? " active" : ""}`}
            onClick={handleToggle}
            aria-label={`Notifications${unreadCount ? ` (${unreadCount} unread)` : ""}`}
            aria-expanded={open}
            aria-haspopup="true"
        >
          <IconBell />
          {unreadCount > 0 && (
              <span className="bell-badge" aria-hidden="true">
            {unreadCount > 9 ? "9+" : unreadCount}
          </span>
          )}
          {open && <span className="navbar-indicator-dot" aria-hidden="true" />}
        </button>
        {open && (
            <NotificationPanel onClose={closePanel} />
        )}
      </div>
  );
};

const Navbar = () => {
  const { user } = useAuth();
  const { theme, resolvedTheme, toggle } = useTheme();
  const location = useLocation();
  const { pathname } = location;
  const [profileOpen, setProfileOpen] = useState(false);
  const [showInstallHelp, setShowInstallHelp] = useState(false);
  const profileRef = useRef(null);
  const profileButtonRef = useRef(null);
  const { isInstalled, canInstallNatively, isMobile, installGuide, handleInstallClick } = usePWAInstall();
  const showDownloadApp = !isInstalled && (canInstallNatively || isMobile);
  const isDarkMode = resolvedTheme === "dark";

  const desktopLinks = user ? [...authLinks, ...secondaryLinks] : guestLinks;

  // closes the profile menu and puts focus back on its trigger, for keyboard users
  const closeProfile = () => {
    setProfileOpen(false);
    profileButtonRef.current?.focus();
  };

  useEffect(() => { setProfileOpen(false); }, [pathname]);

  useEffect(() => {
    if (!profileOpen) return;
    const handler = (e) => { if (e.key === "Escape") closeProfile(); };
    document.addEventListener("keydown", handler);
    return () => document.removeEventListener("keydown", handler);
  }, [profileOpen]);

  useEffect(() => {
    if (!profileOpen) return;
    const handler = (e) => {
      if (profileRef.current && !profileRef.current.contains(e.target))
        setProfileOpen(false);
    };
    document.addEventListener("mousedown", handler);
    return () => document.removeEventListener("mousedown", handler);
  }, [profileOpen]);

  useEffect(() => {
    if (!showInstallHelp) return;

    const handler = (e) => {
      if (e.key === "Escape") {
        setShowInstallHelp(false);
        profileButtonRef.current?.focus();
      }
    };

    document.addEventListener("keydown", handler);
    return () => document.removeEventListener("keydown", handler);
  }, [showInstallHelp]);

  const handleDownloadApp = async () => {
    const result = await handleInstallClick();
    setProfileOpen(false);

    if (result?.status === "accepted" || result?.status === "already-installed") {
      setShowInstallHelp(false);
      return;
    }

    setShowInstallHelp(true);
  };

  return (
      <>
        <a href="#main-content" className="skip-link">Skip to content</a>

        <nav className="navbar" aria-label="Main navigation">
          <div className="navbar-inner">
            <Link to="/" className="navbar-brand">
              <img src="/favicon.png" className="navbar-logo" alt="DasKitta" />
              <span className="navbar-name">DasKitta</span>
            </Link>

            <div className="navbar-links">
              {desktopLinks.map((l) => (
                  <Link
                      key={l.path}
                      to={l.path}
                      className={`navbar-link${pathname === l.path ? " active" : ""}`}
                      aria-current={pathname === l.path ? "page" : undefined}
                  >
                    {l.label}
                  </Link>
              ))}
            </div>

            <div className="navbar-right">
              {user && <BellButton />}

              <span className="navbar-divider" aria-hidden="true" />

              <button
                  className="navbar-theme-btn"
                  onClick={toggle}
                  aria-label={theme === "system" ? (isDarkMode ? "Switch to light mode" : "Switch to dark mode") : (isDarkMode ? "Switch to light mode" : "Switch to dark mode")}
                  title={isDarkMode ? "Light mode" : "Dark mode"}
              >
                {isDarkMode ? <SunIcon /> : <MoonIcon />}
              </button>

              {user ? (
                  <div className="profile-btn-wrap" ref={profileRef}>
                    <button
                        ref={profileButtonRef}
                        className={`navbar-profile-btn${profileOpen ? " active" : ""}`}
                        onClick={() => setProfileOpen((v) => !v)}
                        aria-label="Profile menu"
                        aria-expanded={profileOpen}
                        aria-haspopup="true"
                    >
                      <IconUser size={15} strokeWidth={2} />
                      {profileOpen && <span className="navbar-indicator-dot" aria-hidden="true" />}
                    </button>
                    {profileOpen && (
                        <ProfileDropdown
                            onClose={closeProfile}
                            showDownloadApp={showDownloadApp}
                            onDownloadApp={handleDownloadApp}
                        />
                    )}
                  </div>
              ) : (
                  <>
                    <Link
                        to="/login"
                        state={{ background: location.state?.background || location }}
                        className="navbar-link navbar-link-ghost"
                    >
                      Sign in
                    </Link>
                    <Link
                        to="/register"
                        state={{ background: location.state?.background || location }}
                        className="btn btn-primary btn-sm"
                    >
                      Get started
                    </Link>
                  </>
              )}
            </div>
          </div>
        </nav>

        {showInstallHelp && (
            <div className="modal-backdrop" role="dialog" aria-modal="true" aria-label="Install app help">
              <button
                  type="button"
                  className="modal-blur profile-install-help-blur"
                  aria-label="Close install help"
                  onClick={() => { setShowInstallHelp(false); profileButtonRef.current?.focus(); }}
              />

              <div className="modal-box profile-install-help">
                <button
                    type="button"
                    className="profile-install-help-close"
                    onClick={() => { setShowInstallHelp(false); profileButtonRef.current?.focus(); }}
                    aria-label="Close"
                >
                  <IconClose />
                </button>

                <div className="profile-install-help-icon"><IconShare /></div>
                <h2 className="profile-install-help-title">{installGuide.title}</h2>
                <p className="profile-install-help-subtitle">Follow these steps to add DasKitta on your home screen.</p>

                <ol className="profile-install-help-steps">
                  {installGuide.steps.map((step) => (
                      <li key={step}>{step}</li>
                  ))}
                </ol>
              </div>
            </div>
        )}
      </>
  );
};

export default Navbar;