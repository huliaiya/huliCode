import { createApp } from 'vue';
import App from './config.vue';

const app = createApp(App);
if (window.HuliCodeUI) app.use(window.HuliCodeUI);
app.mount('#app');
