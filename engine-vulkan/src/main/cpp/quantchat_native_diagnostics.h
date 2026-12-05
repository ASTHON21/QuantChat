#pragma once

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <deque>
#include <mutex>
#include <sstream>
#include <string>
#include <sys/stat.h>
#include <thread>
#include <utility>
#include <vector>

namespace quantchat_diag {

constexpr size_t kMaxNativeDiagEvents = 128;
constexpr size_t kMaxNativeFileQueue = 256;

struct NativeDiagEntry {
    int64_t timestamp_ms = 0;
    std::string operation_id;
    std::string module_id;
    std::string event_type;
    std::string severity;
    std::string result;
    std::string error_code;
    int64_t duration_ms = -1;
    std::string details;
};

inline std::string sanitize_field(const std::string& input) {
    std::string out;
    out.reserve(input.size());
    for (char ch : input) {
        if (ch == '\t' || ch == '\n' || ch == '\r' || ch == '\0') {
            out.push_back(' ');
        } else {
            out.push_back(ch);
        }
    }
    return out;
}

class NativeDiagBuffer {
public:
    static NativeDiagBuffer& instance() {
        static NativeDiagBuffer inst;
        return inst;
    }

    ~NativeDiagBuffer() {
        shutdown_file_logging();
    }

    void set_operation_id(const std::string& op_id) {
        std::lock_guard<std::mutex> lock(mu_);
        active_operation_id_ = sanitize_field(op_id);
    }

    std::string current_operation_id() {
        std::lock_guard<std::mutex> lock(mu_);
        return active_operation_id_;
    }

    void configure_file_logging(const std::string& dir, int64_t max_file_bytes, int32_t max_files) {
        std::lock_guard<std::mutex> flock(file_mu_);
        log_dir_ = sanitize_field(dir);
        max_file_bytes_ = max_file_bytes >= 4096 ? max_file_bytes : (512LL * 1024LL);
        max_files_ = (max_files >= 1 && max_files <= 10) ? max_files : 3;
        file_logging_enabled_ = !log_dir_.empty();

        if (file_logging_enabled_ && !writer_started_) {
            stop_writer_.store(false);
            writer_started_ = true;
            writer_thread_ = std::thread([this]() { file_writer_loop(); });
        }
        file_cv_.notify_one();
    }

    void shutdown_file_logging() {
        {
            std::lock_guard<std::mutex> flock(file_mu_);
            if (!writer_started_) {
                file_logging_enabled_ = false;
                return;
            }
            stop_writer_.store(true);
            file_logging_enabled_ = false;
        }
        file_cv_.notify_all();
        if (writer_thread_.joinable()) {
            writer_thread_.join();
        }
        std::lock_guard<std::mutex> flock(file_mu_);
        writer_started_ = false;
    }

    void push(
        const std::string& module_id,
        const std::string& event_type,
        const std::string& severity,
        const std::string& result,
        const std::string& error_code,
        int64_t duration_ms = -1,
        const std::string& details = "",
        const std::string& explicit_operation_id = ""
    ) {
        const auto now_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
            std::chrono::system_clock::now().time_since_epoch()
        ).count();

        std::string resolved_op;
        NativeDiagEntry entry;
        {
            std::lock_guard<std::mutex> lock(mu_);
            resolved_op = explicit_operation_id.empty()
                ? active_operation_id_
                : sanitize_field(explicit_operation_id);
            entry.timestamp_ms = now_ms;
            entry.operation_id = resolved_op;
            entry.module_id = sanitize_field(module_id);
            entry.event_type = sanitize_field(event_type);
            entry.severity = sanitize_field(severity);
            entry.result = sanitize_field(result);
            entry.error_code = sanitize_field(error_code);
            entry.duration_ms = duration_ms;
            entry.details = sanitize_field(details);

            if (queue_.size() >= kMaxNativeDiagEvents) {
                queue_.pop_front();
                ++dropped_count_;
            }
            queue_.push_back(entry);
        }

        enqueue_async_file_line(entry);
    }

    std::string drain_formatted_lines() {
        std::deque<NativeDiagEntry> drained;
        {
            std::lock_guard<std::mutex> lock(mu_);
            drained.swap(queue_);
        }
        if (drained.empty()) {
            return "";
        }
        std::ostringstream ss;
        for (const auto& e : drained) {
            ss << "ts=" << e.timestamp_ms
               << "\top=" << e.operation_id
               << "\tmod=" << e.module_id
               << "\tevt=" << e.event_type
               << "\tsev=" << e.severity
               << "\tres=" << e.result
               << "\terr=" << e.error_code
               << "\tdur=" << e.duration_ms
               << "\tdet=" << e.details
               << "\n";
        }
        return ss.str();
    }

    int32_t dropped_count() {
        std::lock_guard<std::mutex> lock(mu_);
        return dropped_count_;
    }

private:
    void enqueue_async_file_line(const NativeDiagEntry& e) {
        std::ostringstream line;
        line << e.timestamp_ms
             << " | sev=" << e.severity
             << " | mod=" << e.module_id
             << " | op=" << (e.operation_id.empty() ? "-" : e.operation_id)
             << " | evt=" << e.event_type
             << " | res=" << e.result
             << " | err=" << e.error_code
             << " | dur=" << e.duration_ms;
        if (!e.details.empty()) {
            line << " | det=" << e.details;
        }
        line << "\n";

        std::lock_guard<std::mutex> flock(file_mu_);
        if (!file_logging_enabled_) {
            return;
        }
        if (file_queue_.size() >= kMaxNativeFileQueue) {
            file_queue_.pop_front();
        }
        file_queue_.push_back(line.str());
        file_cv_.notify_one();
    }

    void file_writer_loop() {
        while (true) {
            std::deque<std::string> batch;
            std::string dir;
            int64_t max_bytes = 512LL * 1024LL;
            int32_t max_files = 3;
            {
                std::unique_lock<std::mutex> flock(file_mu_);
                file_cv_.wait(flock, [this]() {
                    return stop_writer_.load() || !file_queue_.empty();
                });
                if (file_queue_.empty() && stop_writer_.load()) {
                    break;
                }
                batch.swap(file_queue_);
                dir = log_dir_;
                max_bytes = max_file_bytes_;
                max_files = max_files_;
            }

            if (dir.empty() || batch.empty()) {
                continue;
            }
            write_batch_with_rotation(dir, max_bytes, max_files, batch);
        }
    }

    static int64_t file_size_bytes(const std::string& path) {
        struct stat st{};
        if (::stat(path.c_str(), &st) == 0) {
            return static_cast<int64_t>(st.st_size);
        }
        return 0;
    }

    static void rotate_logs(const std::string& dir, int32_t max_files) {
        if (max_files <= 1) {
            std::string active = dir + "/quantchat_cpp_0.log";
            std::remove(active.c_str());
            return;
        }
        std::string oldest = dir + "/quantchat_cpp_" + std::to_string(max_files - 1) + ".log";
        std::remove(oldest.c_str());
        for (int32_t i = max_files - 2; i >= 0; --i) {
            std::string src = dir + "/quantchat_cpp_" + std::to_string(i) + ".log";
            std::string dst = dir + "/quantchat_cpp_" + std::to_string(i + 1) + ".log";
            std::rename(src.c_str(), dst.c_str());
        }
    }

    static void write_batch_with_rotation(
        const std::string& dir,
        int64_t max_bytes,
        int32_t max_files,
        const std::deque<std::string>& batch
    ) {
        std::string payload;
        for (const auto& line : batch) {
            payload += line;
        }
        std::string active_path = dir + "/quantchat_cpp_0.log";
        if (file_size_bytes(active_path) + static_cast<int64_t>(payload.size()) > max_bytes) {
            rotate_logs(dir, max_files);
        }
        FILE* fp = std::fopen(active_path.c_str(), "ab");
        if (fp != nullptr) {
            std::fwrite(payload.data(), 1, payload.size(), fp);
            std::fclose(fp);
        }
    }

    std::mutex mu_;
    std::deque<NativeDiagEntry> queue_;
    std::string active_operation_id_;
    int32_t dropped_count_ = 0;

    std::mutex file_mu_;
    std::condition_variable file_cv_;
    std::deque<std::string> file_queue_;
    std::string log_dir_;
    int64_t max_file_bytes_ = 512LL * 1024LL;
    int32_t max_files_ = 3;
    bool file_logging_enabled_ = false;
    bool writer_started_ = false;
    std::atomic<bool> stop_writer_{false};
    std::thread writer_thread_;
};

} // namespace quantchat_diag
