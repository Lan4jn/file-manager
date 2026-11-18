const clientCertificateHelpers = {
    async isEnabled() {
        try {
            const res = await api.get('/auth/runtime-config');
            return res.data?.clientCertificateEnabled || false;
        } catch (e) {
            return false;
        }
    },
    async login() {
        // 无body，Bearer
        return await api.post('/auth/certificate-login');
    },
    async getCertificates() {
        return await api.get('/account/certificates');
    },
    async bindCertificate(password) {
        return await api.post('/account/certificates', { password });
    },
    async revokeCertificate(id) {
        return await api.delete('/account/certificates/' + id);
    }
};
