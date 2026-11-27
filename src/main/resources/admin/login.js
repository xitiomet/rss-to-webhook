'use strict';

const form = document.getElementById('login-form');
const password = document.getElementById('password');
const button = document.getElementById('sign-in');
const loginMessage = document.getElementById('login-message');

form.addEventListener('submit', async event => {
    event.preventDefault();
    button.disabled = true;
    loginMessage.textContent = 'Signing in...';
    loginMessage.className = '';
    try {
        const response = await fetch('login', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ password: password.value })
        });
        const data = await response.json().catch(() => ({}));
        if (!response.ok) throw new Error(data.error || `Sign-in failed: HTTP ${response.status}`);
        location.reload();
    } catch (error) {
        loginMessage.textContent = error.message;
        loginMessage.className = 'error';
        password.select();
        button.disabled = false;
    }
});
