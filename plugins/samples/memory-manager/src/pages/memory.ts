import { createApp } from 'vue';
import App from './memory.vue';

const app = createApp(App);
if (window.HuliCodeUI) app.use(window.HuliCodeUI);
app.mount('#app');
