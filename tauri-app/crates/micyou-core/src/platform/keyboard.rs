/*
 * MicYou — Turns your Android device into a high-quality PC microphone.
 * Copyright (C) 2026 LanRhyme <https://github.com/MicYou-Dev/MicYou>
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version, with the MicYou Plugin Exception.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 */

/// Allowed remote keystrokes triggered from the mobile overlay.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RemoteKey {
    Enter,
    Backspace,
}

impl RemoteKey {
    /// Strictly validates incoming wire values at the trust boundary.
    pub fn parse(raw: &str) -> Option<Self> {
        match raw {
            "enter" => Some(Self::Enter),
            "backspace" => Some(Self::Backspace),
            _ => None,
        }
    }
}

#[cfg(target_os = "windows")]
pub fn send_key(key: RemoteKey) -> Result<(), String> {
    use winapi::um::winuser::{
        SendInput, INPUT, INPUT_KEYBOARD, KEYBDINPUT, KEYEVENTF_KEYUP, VK_BACK, VK_RETURN,
    };

    let vk = match key {
        RemoteKey::Enter => VK_RETURN,
        RemoteKey::Backspace => VK_BACK,
    } as u16;

    let make_input = |flags: u32| {
        let mut input: INPUT = unsafe { std::mem::zeroed() };
        input.type_ = INPUT_KEYBOARD;
        unsafe {
            *input.u.ki_mut() = KEYBDINPUT {
                wVk: vk,
                wScan: 0,
                dwFlags: flags,
                time: 0,
                dwExtraInfo: 0,
            };
        }
        input
    };

    let mut inputs = [make_input(0), make_input(KEYEVENTF_KEYUP)];
    let sent = unsafe {
        SendInput(
            inputs.len() as u32,
            inputs.as_mut_ptr(),
            std::mem::size_of::<INPUT>() as i32,
        )
    };
    if sent != inputs.len() as u32 {
        return Err(format!("SendInput injected {sent}/{} events", inputs.len()));
    }
    Ok(())
}

#[cfg(not(target_os = "windows"))]
pub fn send_key(_key: RemoteKey) -> Result<(), String> {
    Err("remote keyboard injection is only supported on Windows".to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parse_accepts_only_allowed_keys() {
        assert_eq!(RemoteKey::parse("enter"), Some(RemoteKey::Enter));
        assert_eq!(RemoteKey::parse("backspace"), Some(RemoteKey::Backspace));
        assert_eq!(RemoteKey::parse("ENTER"), None);
        assert_eq!(RemoteKey::parse("space"), None);
        assert_eq!(RemoteKey::parse(""), None);
    }
}
