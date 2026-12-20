import { createApp } from 'vue';
import App from './clean-cache.vue';

const app = createApp(App);
if (window.HuliCodeUI) app.use(window.HuliCodeUI);
app.mount('#app');
