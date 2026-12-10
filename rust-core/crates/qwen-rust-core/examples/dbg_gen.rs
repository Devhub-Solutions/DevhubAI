//! Debug: xem raw response của mistral.rs với GGUF Qwen3 (content vs reasoning_content).
use mistralrs::{
    GgufModelBuilder, RequestBuilder, SamplingParams, TextMessageRole, TextMessages,
};

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let dir = args.get(1).cloned().unwrap_or_else(|| "/home/z/models".into());
    let file = args
        .get(2)
        .cloned()
        .unwrap_or_else(|| "Qwen3-0.6B-Q4_K_M.gguf".into());
    let prompt = args
        .get(3)
        .cloned()
        .unwrap_or_else(|| "Nói ngắn gọn: Java FFM là gì?".into());
    let thinking = args.get(4).map(|s| s == "true").unwrap_or(false);

    let rt = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .enable_all()
        .build()
        .unwrap();

    rt.block_on(async move {
        let t0 = std::time::Instant::now();
        let model = GgufModelBuilder::new(dir, vec![file.clone()])
            .with_force_cpu()
            .build()
            .await
            .unwrap();
        println!("[load] {:?}", t0.elapsed());

        // Xem prompt render thực tế với enable_thinking=false
        let msgs = TextMessages::new()
            .add_message(TextMessageRole::User, prompt.clone())
            .enable_thinking(thinking);
        let toks = model
            .tokenize(either::Either::Left(msgs.clone()), None, true, true, Some(thinking))
            .await
            .unwrap();
        println!("[prompt_tokens] {}", toks.len());
        let decoded = model.detokenize(toks.clone(), false).await.unwrap();
        println!("[rendered_prompt] {:?}", decoded);

        let rb: RequestBuilder = msgs.into();
        let sampling = SamplingParams {
            temperature: Some(0.6),
            top_k: Some(40),
            top_p: Some(0.95),
            max_len: Some(48),
            ..SamplingParams::neutral()
        };
        let rb = rb.set_sampling(sampling);
        let t1 = std::time::Instant::now();
        let response = model.send_chat_request(rb).await.unwrap();
        println!("[gen] {:?}", t1.elapsed());
        println!("usage: {:?}", response.usage);
        for c in &response.choices {
            println!("finish_reason: {:?}", c.finish_reason);
            println!("content: {:?}", c.message.content);
            #[cfg(feature = "mistralrs")]
            println!("reasoning: {:?}", c.message.reasoning_content);
        }
    });
}
